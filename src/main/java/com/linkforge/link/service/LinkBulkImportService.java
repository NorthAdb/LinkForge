package com.linkforge.link.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.common.exception.RateLimitedException;
import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RateLimitKeys;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.dto.CreateShortLinkRequest;
import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.link.dto.ImportResponse;
import com.linkforge.link.support.CsvImportParser;
import com.linkforge.link.support.ImportIdempotencyLease;
import com.linkforge.security.AuthUser;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Synchronous multipart CSV bulk import with Redis-backed idempotency leasing
 * ({@link ImportIdempotencyLease}), per-request rate limiting, row-by-row
 * validation, and partial-success reporting.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LinkBulkImportService {

    /** D-C3-25/16: 256 KiB per import file, 100 data rows per import. */
    private static final int MAX_IMPORT_BYTES = 256 * 1024;
    private static final int MAX_IMPORT_ROWS = 100;
    private static final String COLUMN_ORIGINAL_URL = "original_url";
    private static final ObjectMapper IMPORT_RESULT_JSON = new ObjectMapper();

    private final ShortLinkCrudService crudService;
    private final StringRedisTemplate stringRedisTemplate;
    private final LinkForgeProperties properties;
    private final RedisRateLimiter rateLimiter;
    private final MeterRegistry meterRegistry;
    private final ImportIdempotencyLease importLease;

    private record StoredImport(String fingerprint, ImportResponse result) {}

    public ImportResponse importCsv(MultipartFile file, String idempotencyKey) {
        AuthUser user = ShortLinkCrudService.requireUser();
        LinkForgeProperties.RateLimit rl = properties.getRateLimit();
        boolean keyed = idempotencyKey != null && !idempotencyKey.isBlank()
                && file != null && !file.isEmpty();
        String idemKey = keyed
                ? rl.getKeyPrefix() + "idem-import:" + user.getUserId() + ":" + idempotencyKey : null;
        byte[] fileBytes = null;
        String fileFingerprint = null;
        ImportIdempotencyLease.Lease lease = null;
        if (keyed) {
            try {
                fileBytes = file.getBytes();
            } catch (IOException ex) {
                throw new BizException("failed to read uploaded file");
            }
            fileFingerprint = LinkCreateIdempotency.sha256Hex(fileBytes);
            ImportResponse replayed = replayIdempotentImport(idemKey, fileFingerprint);
            if (replayed != null) {
                return replayed;
            }
            try {
                lease = acquireImportLease(idemKey, fileFingerprint);
            } catch (LeaseAlreadySettled settled) {
                return settled.response;
            }
        }
        boolean writesStarted = false;
        try {
            RateLimitDecision decision = rateLimiter.acquire(
                    RateLimitKeys.sw(rl.getKeyPrefix(), "import:user:" + user.getUserId()),
                    rl.getImportMax(), rl.getImportWindowSeconds());
            if (!decision.allowed()) {
                meterRegistry.counter("linkforge.ratelimit.rejected", "entry", "import").increment();
                throw new RateLimitedException(decision.retryAfterSeconds());
            }
            if (file == null || file.isEmpty()) {
                throw new BizException("file is required");
            }
            if (file.getSize() > MAX_IMPORT_BYTES) {
                throw new BizException("file must be at most 256 KiB");
            }
            String text;
            try {
                text = new String(fileBytes != null ? fileBytes : file.getBytes(), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new BizException("failed to read uploaded file");
            }

            CsvImportParser.ParsedCsv parsed = CsvImportParser.parse(text);
            if (!parsed.header().contains(COLUMN_ORIGINAL_URL)) {
                throw new BizException("missing required column " + COLUMN_ORIGINAL_URL);
            }
            if (parsed.rows().size() > MAX_IMPORT_ROWS) {
                throw new BizException("at most " + MAX_IMPORT_ROWS + " data rows per import");
            }
            Map<String, Integer> columns = new HashMap<>();
            for (int i = 0; i < parsed.header().size(); i++) {
                columns.putIfAbsent(parsed.header().get(i), i);
            }
            List<ImportResponse.RowSuccess> successes = new ArrayList<>();
            List<ImportResponse.RowFailure> failures = new ArrayList<>();
            writesStarted = true;
            for (CsvImportParser.CsvRow row : parsed.rows()) {
                if (row.cells().stream().allMatch(c -> c == null || c.isBlank())) {
                    continue;
                }
                try {
                    CreateShortLinkResponse created = crudService.doCreate(importRowRequest(row, columns), user);
                    successes.add(new ImportResponse.RowSuccess(row.fileLine(), created.getCode()));
                } catch (BizException | DataIntegrityViolationException ex) {
                    failures.add(new ImportResponse.RowFailure(row.fileLine(), rowReason(ex)));
                }
            }
            ImportResponse result = new ImportResponse(successes.size(), failures.size(), successes, failures);
            if (idemKey != null) {
                settleIdempotentImport(idemKey, fileFingerprint, result, lease);
            }
            return result;
        } catch (RuntimeException ex) {
            if (lease != null && !writesStarted) {
                releaseImportLease(idemKey, lease);
            }
            throw ex;
        }
    }

    private ImportIdempotencyLease.Lease acquireImportLease(String idemKey, String fileFingerprint) {
        ImportIdempotencyLease.Lease lease;
        try {
            lease = importLease.tryAcquire(idemKey, fileFingerprint);
        } catch (Exception ex) {
            log.warn("import idempotency lease acquire failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease").increment();
            return null;
        }
        if (lease != null) {
            return lease;
        }
        String current;
        try {
            current = importLease.peek(idemKey);
        } catch (Exception ex) {
            log.warn("import idempotency lease peek failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease_peek").increment();
            throw new BizException(409, "IDEMPOTENCY_IN_PROGRESS");
        }
        if (ImportIdempotencyLease.isPending(current)) {
            if (!fileFingerprint.equals(ImportIdempotencyLease.pendingFingerprint(current))) {
                throw LinkCreateIdempotency.idempotencyReused();
            }
            throw new BizException(409, "IDEMPOTENCY_IN_PROGRESS");
        }
        ImportResponse replayed = replayIdempotentImport(idemKey, fileFingerprint);
        if (replayed != null) {
            throw new LeaseAlreadySettled(replayed);
        }
        try {
            lease = importLease.tryAcquire(idemKey, fileFingerprint);
        } catch (Exception ex) {
            log.warn("import idempotency lease re-acquire failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease").increment();
            return null;
        }
        if (lease == null) {
            throw new BizException(409, "IDEMPOTENCY_IN_PROGRESS");
        }
        return lease;
    }

    private static final class LeaseAlreadySettled extends RuntimeException {
        private final transient ImportResponse response;

        private LeaseAlreadySettled(ImportResponse response) {
            this.response = response;
        }
    }

    private void releaseImportLease(String idemKey, ImportIdempotencyLease.Lease lease) {
        try {
            importLease.release(idemKey, lease);
        } catch (Exception ex) {
            log.warn("import idempotency lease release failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease_release").increment();
        }
    }

    private ImportResponse replayIdempotentImport(String idemKey, String fileFingerprint) {
        String stored;
        try {
            stored = stringRedisTemplate.opsForValue().get(idemKey);
        } catch (Exception ex) {
            log.warn("import idempotency read failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_get").increment();
            return null;
        }
        if (stored == null || stored.isBlank() || ImportIdempotencyLease.isPending(stored)) {
            return null;
        }
        StoredImport parsed;
        try {
            parsed = IMPORT_RESULT_JSON.readValue(stored, StoredImport.class);
        } catch (JsonProcessingException ex) {
            log.warn("import idempotency value unreadable for {}, treating as a miss", idemKey);
            return null;
        }
        if (!parsed.fingerprint().equals(fileFingerprint)) {
            throw new BizException(409, "IDEMPOTENCY_KEY_REUSED: this Idempotency-Key "
                    + "was already used with a different import file");
        }
        return parsed.result();
    }

    private void settleIdempotentImport(String idemKey, String fileFingerprint, ImportResponse result,
                                        ImportIdempotencyLease.Lease lease) {
        try {
            String json = IMPORT_RESULT_JSON.writeValueAsString(new StoredImport(fileFingerprint, result));
            Duration ttl = Duration.ofSeconds(properties.getRateLimit().getIdempotencyTtlSeconds());
            if (lease != null) {
                if (!importLease.settle(idemKey, lease, json, ttl)) {
                    log.warn("import idempotency lease lost before settle for {}", idemKey);
                    meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease_lost").increment();
                }
            } else {
                stringRedisTemplate.opsForValue().set(idemKey, json, ttl);
            }
        } catch (Exception ex) {
            log.warn("import idempotency settle failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_settle").increment();
        }
    }

    private static CreateShortLinkRequest importRowRequest(CsvImportParser.CsvRow row,
                                                           Map<String, Integer> columns) {
        CreateShortLinkRequest request = new CreateShortLinkRequest();
        String url = cell(row, columns, COLUMN_ORIGINAL_URL);
        if (url == null || url.isBlank()) {
            throw new BizException("original_url required");
        }
        request.setOriginalUrl(url.trim());
        setIfPresent(request, row, columns, "title", CreateShortLinkRequest::setTitle);
        setIfPresent(request, row, columns, "custom_code", CreateShortLinkRequest::setCustomCode);
        setIfPresent(request, row, columns, "access_password", CreateShortLinkRequest::setAccessPassword);
        setIfPresent(request, row, columns, "utm_source", CreateShortLinkRequest::setUtmSource);
        setIfPresent(request, row, columns, "utm_medium", CreateShortLinkRequest::setUtmMedium);
        setIfPresent(request, row, columns, "utm_campaign", CreateShortLinkRequest::setUtmCampaign);
        setIfPresent(request, row, columns, "utm_term", CreateShortLinkRequest::setUtmTerm);
        setIfPresent(request, row, columns, "utm_content", CreateShortLinkRequest::setUtmContent);
        String expireAt = cell(row, columns, "expire_at");
        if (expireAt != null && !expireAt.isBlank()) {
            try {
                request.setExpireAt(LocalDateTime.parse(expireAt.trim()));
            } catch (DateTimeParseException ex) {
                throw new BizException("expire_at must be ISO-8601 like 2027-01-01T00:00:00");
            }
        }
        return request;
    }

    private static void setIfPresent(CreateShortLinkRequest request, CsvImportParser.CsvRow row,
                                     Map<String, Integer> columns, String column,
                                     BiConsumer<CreateShortLinkRequest, String> setter) {
        String value = cell(row, columns, column);
        if (value != null && !value.isBlank()) {
            setter.accept(request, value.trim());
        }
    }

    private static String cell(CsvImportParser.CsvRow row, Map<String, Integer> columns, String name) {
        Integer index = columns.get(name);
        if (index == null || index >= row.cells().size()) {
            return null;
        }
        return row.cells().get(index);
    }

    private static String rowReason(Exception ex) {
        if (ex instanceof DataIntegrityViolationException) {
            return "row violates a database constraint";
        }
        return ex.getMessage();
    }
}
