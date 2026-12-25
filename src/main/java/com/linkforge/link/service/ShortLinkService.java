package com.linkforge.link.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.common.exception.RateLimitedException;
import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RateLimitKeys;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.common.result.PageResponse;
import com.linkforge.common.util.ClientIps;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.dto.CreateShortLinkRequest;
import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.link.dto.ImportResponse;
import com.linkforge.link.dto.LinkPreviewRequest;
import com.linkforge.link.dto.LinkPreviewResponse;
import com.linkforge.link.dto.ShortLinkDetail;
import com.linkforge.link.dto.UpdateShortLinkRequest;
import com.linkforge.link.dto.VariantSpec;
import com.linkforge.link.entity.LinkVariant;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.mapper.LinkVariantMapper;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.link.service.LinkVersionHistory.Operation;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import com.linkforge.link.support.CacheBus;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.link.support.ClickFilter;
import com.linkforge.link.support.CsvFormat;
import com.linkforge.link.support.CsvImportParser;
import com.linkforge.link.support.ImportIdempotencyLease;
import com.linkforge.link.support.LinkAccessTokens;
import com.linkforge.link.support.LinkTags;
import com.linkforge.link.support.LinkValidations;
import com.linkforge.link.support.MatchRule;
import com.linkforge.link.support.PhishingPolicy;
import com.linkforge.link.support.RoutingSnapshotCache;
import com.linkforge.link.support.ShortCodes;
import com.linkforge.link.support.ShortLinkRowLoader;
import com.linkforge.link.support.SingleFlight;
import com.linkforge.link.support.TargetPolicy;
import com.linkforge.link.support.UrlLocalCache;
import com.linkforge.link.support.UtmMerger;
import com.linkforge.link.support.VariantPicker;
import com.linkforge.security.AuthUser;
import com.linkforge.security.UserContext;
import com.linkforge.stats.service.ClickRecordService;
import com.linkforge.stats.support.ClickDimensions;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class ShortLinkService {

    private static final String CACHE_KEY_PREFIX = "linkforge:code:";
    private static final String ABSENT_KEY_PREFIX = "linkforge:absent:";
    private static final String ABSENT_SENTINEL = "1";
    private static final int CODE_ATTEMPTS = 16;
    private static final long STALE_WRITEBACK_CLEAR_MS = 1000;
    /** D-C1-8: captured unknown props that would smuggle click attribution are a 400;
     * every other unknown prop keeps the silent-ignore contract. */
    private static final Pattern UTM_PREFIX = Pattern.compile("^utm", Pattern.CASE_INSENSITIVE);
    private static final Set<String> CLICK_ATTRIBUTION_IDS = Set.of(
            "gclid", "fbclid", "msclkid", "ttclid", "yclid", "dclid", "igshid", "wbraid", "gbraid");
    /** D-C3-7: hard cap on variants per link. */
    private static final int MAX_VARIANTS = 10;
    /** D-C3-25/16: 256 KiB per import file, 100 data rows per import. */
    private static final int MAX_IMPORT_BYTES = 256 * 1024;
    private static final int MAX_IMPORT_ROWS = 100;
    private static final String COLUMN_ORIGINAL_URL = "original_url";

    private final ShortLinkMapper shortLinkMapper;
    private final LinkVariantMapper variantMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final LinkForgeProperties properties;
    private final ClickRecordService clickRecordService;
    private final RedisRateLimiter rateLimiter;
    private final MeterRegistry meterRegistry;
    private final CodeBloomFilter codeBloom;
    private final CacheBus cacheBus;
    private final SingleFlight<String, Snapshot> singleFlight;
    private final ShortLinkRowLoader rowLoader;
    private final UrlLocalCache urlLocalCache;
    private final RoutingSnapshotCache routingSnapshotCache;
    private final ClickFilter clickFilter;
    private final PhishingPolicy phishingPolicy;
    private final LinkAccessTokens linkAccessTokens;
    private final TransactionTemplate transactionTemplate;
    private final org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    private final ImportIdempotencyLease importLease;
    private final LinkVersionHistory versionHistory;
    private final LinkCreateIdempotency createIdempotency;

    private final ScheduledExecutorService evictor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cache-evictor");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdownEvictor() {
        evictor.shutdown();
    }

    public CreateShortLinkResponse create(CreateShortLinkRequest request, String idempotencyKey) {
        AuthUser user = requireUser();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            enforceCreateRate(user);
            rejectSmuggledAttribution(request.getUnknown());
            return doCreate(request, user);
        }

        rejectSmuggledAttribution(request.getUnknown());
        String keyHash = sha256Hex(idempotencyKey);
        String fingerprint = createFingerprint(request);
        var committed = createIdempotency.find(user, keyHash);
        if (committed != null) {
            return replayCreateResult(committed, fingerprint);
        }

        String legacyKey = properties.getRateLimit().getKeyPrefix() + "idem:" + user.getUserId() + ":" + idempotencyKey;
        CreateShortLinkResponse legacy = replayLegacyCreate(legacyKey, user, request, fingerprint);
        if (legacy != null) {
            return legacy;
        }

        CreateAttempt attempt = transactionTemplate.execute(status -> {
            var concurrent = createIdempotency.lock(user, keyHash);
            if (concurrent != null) {
                return new CreateAttempt(replayCreateResult(concurrent, fingerprint), false);
            }
            enforceCreateRate(user);
            CreateShortLinkResponse response = insertLink(prepareCreate(request, user));
            createIdempotency.complete(user, keyHash, fingerprint, response,
                    Math.max(1, properties.getRateLimit().getIdempotencyTtlSeconds()));
            return new CreateAttempt(response, true);
        });
        return attempt.created() ? publishCreatedLink(attempt.response()) : attempt.response();
    }

    private record CreateAttempt(CreateShortLinkResponse response, boolean created) {}

    private static CreateShortLinkResponse replayCreateResult(LinkCreateIdempotency.Result result, String fingerprint) {
        if (!result.fingerprint().equals(fingerprint)) {
            throw idempotencyReused();
        }
        return result.response();
    }

    private void enforceCreateRate(AuthUser user) {
        LinkForgeProperties.RateLimit rl = properties.getRateLimit();
        RateLimitDecision decision = rateLimiter.acquire(
                RateLimitKeys.sw(rl.getKeyPrefix(), "create:user:" + user.getUserId()),
                rl.getCreateMax(), rl.getCreateWindowSeconds());
        if (!decision.allowed()) {
            meterRegistry.counter("linkforge.ratelimit.rejected", "entry", "create").increment();
            throw new RateLimitedException(decision.retryAfterSeconds());
        }
    }

    /**
     * Reads a pre-upgrade Redis result while the original key has not expired.
     * A code owned by a different user is treated as a miss.
     *
     * <p>Settled value formats, oldest first: a pre-3b plain code (no
     * fingerprint); batch 3b {@code v2:<create-v1 fingerprint>:<code>}; audit
     * fix M4 {@code v3:<create-v2 fingerprint>:<code>}. A fingerprint mismatch
     * is a 409 IDEMPOTENCY_KEY_REUSED, never a silent replay. The legacy
     * formats never recorded the access password itself (3b stored only
     * whether one was set), so they cannot prove a password-bearing retry
     * equal: such a retry against a {@code v2:} or plain value fails closed
     * with the same 409. A password-free retry against a {@code v2:} value is
     * still verified against the legacy fingerprint and replays on a match.
     * Legacy values age out with the 24h TTL.
     */
    private CreateShortLinkResponse replayLegacyCreate(String idemKey, AuthUser user,
                                                        CreateShortLinkRequest request, String fingerprint) {
        String settled;
        try {
            settled = stringRedisTemplate.opsForValue().get(idemKey);
        } catch (Exception ex) {
            // Durable records have already been checked. Redis is only an upgrade fallback.
            log.warn("legacy create idempotency lookup failed for user {}", user.getUserId());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_get").increment();
            return null;
        }
        if (settled == null || settled.isBlank()) {
            return null;
        }
        if ("pending".equals(settled)) {
            throw new BizException(503, "idempotent create still in progress, retry later");
        }
        boolean passwordRequest = hasAccessPassword(request);
        String code = settled;
        if (settled.startsWith("v3:")) {
            int split = settled.indexOf(':', 3);
            if (split > 3) {
                String storedFingerprint = settled.substring(3, split);
                code = settled.substring(split + 1);
                if (!storedFingerprint.equals(fingerprint)) {
                    throw idempotencyReused();
                }
            }
        } else if (settled.startsWith("v2:")) {
            int split = settled.indexOf(':', 3);
            if (split > 3) {
                String storedFingerprint = settled.substring(3, split);
                code = settled.substring(split + 1);
                if (passwordRequest) {
                    // M4 fail-closed: the legacy fingerprint holds no password
                    // material, so equality of a password-bearing retry is
                    // unprovable — the caller must pick a fresh key.
                    throw idempotencyReused();
                }
                if (!storedFingerprint.equals(createLegacyFingerprint(request))) {
                    throw idempotencyReused();
                }
            }
        } else if (passwordRequest) {
            // Plain pre-3b code: no fingerprint at all — same fail-closed rule.
            throw idempotencyReused();
        }
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
        if (link == null || link.getCreatedBy() == null || !link.getCreatedBy().equals(user.getUserId())) {
            return null;
        }
        return new CreateShortLinkResponse(link.getId(), link.getCode(), link.getOriginalUrl(),
                "/r/" + link.getCode());
    }

    private static BizException idempotencyReused() {
        return new BizException(409, "IDEMPOTENCY_KEY_REUSED: this Idempotency-Key "
                + "was already used with a different request body");
    }

    /** The password counts as set exactly when storage would commit one
     * ({@link #encodeAccessPassword} stores null for null/blank input). */
    private static boolean hasAccessPassword(CreateShortLinkRequest request) {
        return request.getAccessPassword() != null && !request.getAccessPassword().isBlank();
    }

    /**
     * Audit fix M4: stable fingerprint of a create request, format
     * {@code create-v2} — SHA-256 over a length-prefixed canonical form (fixed
     * field order; variants sorted by key; tags in their normalized stored
     * form), plus the pepper version segment {@code pv1}. Unlike create-v1,
     * the password contributes its HMAC-SHA256 under the configured pepper
     * ({@code linkforge.idempotency.pepper}): two requests whose passwords
     * differ now fingerprint differently, while the plaintext — and any bare
     * hash of a low-entropy password — never enters the fingerprint or persisted result.
     * An absent password contributes the null marker, so set-vs-unset always
     * differs.
     *
     * <p>The HMAC input is the password exactly as storage commits it:
     * {@link #encodeAccessPassword} trims before encoding, so the fingerprint
     * HMACs the trimmed bytes (audit M4 B: the fingerprint's normalization
     * must match the storage semantics — a request that would store the same
     * credential must fingerprint the same).
     */
    private String createFingerprint(CreateShortLinkRequest request) {
        StringBuilder sb = new StringBuilder("create-v2");
        appendField(sb, "pepperVersion", "pv1");
        appendCanonicalCreateFields(sb, request);
        appendField(sb, "accessPasswordHmac",
                hasAccessPassword(request) ? passwordHmacHex(request.getAccessPassword()) : null);
        appendVariantFields(sb, request);
        return sha256Hex(sb.toString());
    }

    /**
     * The batch-3b {@code create-v1} fingerprint, kept verbatim: settled
     * {@code v2:} values still in Redis (24h TTL) are verified against it for
     * password-free retries (see {@link #replayLegacyCreate}).
     */
    private static String createLegacyFingerprint(CreateShortLinkRequest request) {
        StringBuilder sb = new StringBuilder("create-v1");
        appendCanonicalCreateFields(sb, request);
        appendField(sb, "accessPasswordSet", hasAccessPassword(request) ? "1" : "0");
        appendVariantFields(sb, request);
        return sha256Hex(sb.toString());
    }

    /** Canonical fields shared by create-v1 and create-v2, in fixed order. */
    private static void appendCanonicalCreateFields(StringBuilder sb, CreateShortLinkRequest request) {
        appendField(sb, "originalUrl", request.getOriginalUrl());
        appendField(sb, "customCode", request.getCustomCode());
        appendField(sb, "expireAt", request.getExpireAt() == null ? null : request.getExpireAt().toString());
        appendField(sb, "title", request.getTitle());
        appendField(sb, "utmSource", request.getUtmSource());
        appendField(sb, "utmMedium", request.getUtmMedium());
        appendField(sb, "utmCampaign", request.getUtmCampaign());
        appendField(sb, "utmTerm", request.getUtmTerm());
        appendField(sb, "utmContent", request.getUtmContent());
        appendField(sb, "tags", LinkTags.normalize(request.getTags()));
    }

    private static void appendVariantFields(StringBuilder sb, CreateShortLinkRequest request) {
        if (request.getVariants() != null) {
            List<VariantSpec> sorted = new ArrayList<>(request.getVariants());
            sorted.sort(java.util.Comparator.comparing(VariantSpec::getKey,
                    java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
            for (VariantSpec spec : sorted) {
                appendField(sb, "variant.key", spec.getKey());
                appendField(sb, "variant.url", spec.getUrl());
                appendField(sb, "variant.weight", spec.getWeight() == null ? null : spec.getWeight().toString());
                appendField(sb, "variant.matchRule", spec.getMatchRule());
            }
        }
    }

    /** HMAC-SHA256 (hex) of the stored-form password under the configured pepper. */
    private String passwordHmacHex(String accessPassword) {
        String pepper = properties.getIdempotency().getPepper();
        if (pepper == null || pepper.isBlank()) {
            pepper = "linkforge-dev-idempotency-pepper";
        }
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                    mac.doFinal(accessPassword.trim().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        sb.append('\n').append(name).append('=');
        if (value == null) {
            sb.append("-1:");
        } else {
            sb.append(value.length()).append(':').append(value);
        }
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private CreateShortLinkResponse doCreate(CreateShortLinkRequest request, AuthUser user) {
        PreparedCreate prepared = prepareCreate(request, user);
        CreateShortLinkResponse response = transactionTemplate.execute(status -> insertLink(prepared));
        return publishCreatedLink(response);
    }

    private record PreparedCreate(ShortLink link, String customCode, List<LinkVariant> variants) {}

    private PreparedCreate prepareCreate(CreateShortLinkRequest request, AuthUser user) {
        String url = mergeUtm(request.getOriginalUrl().trim(), UtmMerger.canonical(request.getUtmSource(),
                request.getUtmMedium(), request.getUtmCampaign(), request.getUtmTerm(), request.getUtmContent()));
        LinkValidations.requireHttpUrl(url);
        rejectBlockedTarget(url);
        if (request.getExpireAt() != null && !request.getExpireAt().isAfter(LocalDateTime.now())) {
            throw new BizException("expireAt must be in the future");
        }
        // D-C3-7: validate before ANY write so a bad variant cannot leave a minted link.
        List<LinkVariant> variants = request.getVariants() == null
                ? List.of() : validateVariants(request.getVariants());
        String customCode = request.getCustomCode() == null ? null : request.getCustomCode().trim();
        if (customCode != null && !customCode.isEmpty()) {
            LinkValidations.requireValidCustomCode(customCode);
        }
        String passwordHash = encodeAccessPassword(request.getAccessPassword());
        // Batch 3a: tags normalize (and 400 on a bad tag) before any write, like variants.
        String tags = LinkTags.normalize(request.getTags());

        ShortLink link = new ShortLink();
        link.setTenantId(user.getTenantId());
        link.setOriginalUrl(url);
        link.setTitle(request.getTitle());
        link.setTags(tags);
        link.setStatus(1);
        link.setLinkVersion(1L);
        link.setExpireAt(request.getExpireAt());
        link.setCreatedBy(user.getUserId());
        link.setCreatedAt(LocalDateTime.now());
        link.setUpdatedAt(LocalDateTime.now());
        link.setAccessPasswordHash(passwordHash);

        return new PreparedCreate(link, customCode, variants);
    }

    private CreateShortLinkResponse insertLink(PreparedCreate prepared) {
        ShortLink link = prepared.link();
        String customCode = prepared.customCode();
        List<LinkVariant> variants = prepared.variants();
        // uk_code guards the short-code namespace. InnoDB rolls back just a duplicate
        // INSERT statement, so random-code collisions can retry inside this transaction.
        boolean inserted = false;
        if (customCode != null && !customCode.isEmpty()) {
            link.setCode(customCode);
            try {
                shortLinkMapper.insert(link);
                inserted = true;
            } catch (DuplicateKeyException ex) {
                throw new BizException(409, "code already exists");
            }
        } else {
            for (int attempt = 0; attempt < CODE_ATTEMPTS && !inserted; attempt++) {
                link.setCode(ShortCodes.randomCode(properties.getShortLink().getCodeLength()));
                try {
                    shortLinkMapper.insert(link);
                    inserted = true;
                } catch (DuplicateKeyException ex) {
                    log.info("short code collision on {}, retrying (attempt {})", link.getCode(), attempt + 1);
                }
            }
        }
        if (!inserted) {
            throw new BizException("failed to allocate short code");
        }
        if (!variants.isEmpty()) {
            insertVariants(link, variants);
        }
        versionHistory.append(link, toViews(variants), link.getCreatedBy(), Operation.CREATE, null);
        return new CreateShortLinkResponse(link.getId(), link.getCode(), link.getOriginalUrl(),
                "/r/" + link.getCode());
    }

    private CreateShortLinkResponse publishCreatedLink(CreateShortLinkResponse response) {
        String code = response.getCode();
        codeBloom.put(code);
        cacheBus.publishBloomPut(code);
        clearAbsent(code);
        cacheUrl(code, response.getOriginalUrl());
        meterRegistry.counter("linkforge.links.created").increment();
        return response;
    }

    public PageResponse<ShortLinkDetail> list(int page, int size, String keyword, String tag) {
        AuthUser user = requireUser();
        return pageOwn(user, Math.max(1, page), size < 1 || size > 100 ? 20 : size, keyword, tag);
    }

    private PageResponse<ShortLinkDetail> pageOwn(AuthUser user, long current, long pageSize,
                                                  String keyword, String tag) {
        LambdaQueryWrapper<ShortLink> query = new LambdaQueryWrapper<ShortLink>()
                .eq(ShortLink::getTenantId, user.getTenantId())
                .orderByDesc(ShortLink::getId);
        if (!isTenantWide(user)) {
            query.eq(ShortLink::getCreatedBy, user.getUserId());
        }
        applyFilters(query, keyword, tag);
        Page<ShortLink> result = shortLinkMapper.selectPage(new Page<>(current, pageSize), query);
        List<ShortLinkDetail> records = result.getRecords().stream().map(ShortLinkService::toDetail).toList();
        return new PageResponse<>(records, result.getTotal(), result.getCurrent(), result.getSize(), result.getPages());
    }

    /**
     * Batch 3a list/export filters (both feed pageOwn, so the export's row set is
     * the list's row set). keyword: case rules follow each column's collation
     * (code stays case-sensitive per V4); LIKE wildcards in the input are escaped
     * so a search for "50%" means the literal text. tag: whole-word FIND_IN_SET
     * over the normalized stored string — a substring ("dev" in "devops") never
     * matches; an out-of-vocabulary tag value simply matches nothing.
     */
    private static void applyFilters(LambdaQueryWrapper<ShortLink> query, String keyword, String tag) {
        if (keyword != null && !keyword.isBlank()) {
            String trimmed = keyword.trim();
            if (trimmed.length() > 64) {
                throw new BizException(400, "keyword must be at most 64 characters");
            }
            String pattern = escapeLike(trimmed);
            query.and(w -> w.like(ShortLink::getCode, pattern)
                    .or().like(ShortLink::getTitle, pattern)
                    .or().like(ShortLink::getOriginalUrl, pattern));
        }
        if (tag != null && !tag.isBlank()) {
            String normalized = tag.trim().toLowerCase(Locale.ROOT);
            if (!LinkTags.isValidTag(normalized)) {
                query.apply("1 = 0");
            } else {
                query.apply("FIND_IN_SET({0}, tags)", normalized);
            }
        }
    }

    /** Backslash is MySQL's default LIKE escape; it must escape itself first. */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** CSV of every own link (optionally keyword/tag filtered), capped at 10k rows;
     * BOM keeps Excel happy with UTF-8. */
    public String exportOwnCsv(String keyword, String tag) {
        AuthUser user = requireUser();
        StringBuilder sb = new StringBuilder("\uFEFFcode,original_url,title,status,expire_at,created_at\n");
        int exported = 0;
        long page = 1;
        while (exported < 10000) {
            PageResponse<ShortLinkDetail> chunk = pageOwn(user, page++, 500, keyword, tag);
            for (ShortLinkDetail link : chunk.getRecords()) {
                sb.append(csvRow(link));
                exported++;
            }
            if (chunk.getRecords().isEmpty() || chunk.getCurrent() >= chunk.getPages()) {
                break;
            }
        }
        return sb.toString();
    }

    private static String csvRow(ShortLinkDetail l) {
        return String.join(",",
                CsvFormat.escapeSpreadsheet(l.getCode()),
                CsvFormat.escapeSpreadsheet(l.getOriginalUrl()),
                CsvFormat.escapeSpreadsheet(l.getTitle()),
                CsvFormat.escapeSpreadsheet(l.getStatus() == null ? "" : String.valueOf(l.getStatus())),
                CsvFormat.escape(l.getExpireAt() == null ? "" : l.getExpireAt().toString()),
                CsvFormat.escape(l.getCreatedAt() == null ? "" : l.getCreatedAt().toString())) + "\n";
    }

    /**
     * D-C3-14..25: synchronous CSV import. One import:user sliding-window token per
     * request (D-C3-22, never the create:user window); structural rejects fire before
     * ANY write; then each record runs {@link #doCreate} independently so one bad row
     * is a report entry while its neighbours stay committed (D-C3-19/20/21 — Bloom,
     * broadcast and cache warm come from doCreate's tail, no divergent validation).
     */
    /** Stored import outcome for an Idempotency-Key: the file fingerprint guards
     * the replay exactly like the create fingerprint guards its own. */
    private record StoredImport(String fingerprint, ImportResponse result) {
    }

    private static final ObjectMapper IMPORT_RESULT_JSON = new ObjectMapper();

    public ImportResponse importCsv(MultipartFile file, String idempotencyKey) {
        AuthUser user = requireUser();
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
            fileFingerprint = sha256Hex(fileBytes);
            // Batch 3b: a stored outcome replays BEFORE the import bucket is
            // touched (same quota rule as create); a different file under the
            // same key is a 409, never a silent second import.
            ImportResponse replayed = replayIdempotentImport(idemKey, fileFingerprint);
            if (replayed != null) {
                return replayed;
            }
            // Audit fix M5: the settled cache alone cannot stop two CONCURRENT
            // same-key imports (both read a miss, both execute). Take the
            // in-flight lease before any row is written; only the holder runs.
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
            // From here on a failure may leave committed rows behind, so the
            // lease is no longer released — it settles or expires (see the M5
            // scope note on acquireImportLease).
            writesStarted = true;
            for (CsvImportParser.CsvRow row : parsed.rows()) {
                if (row.cells().stream().allMatch(c -> c == null || c.isBlank())) {
                    continue;
                }
                try {
                    CreateShortLinkResponse created = doCreate(importRowRequest(row, columns), user);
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
            // Pre-write failures (bucket rejection, structural 400s) hand the
            // lease back at once so a corrected retry is not stuck behind the
            // TTL; post-write failures keep it until settle/TTL instead.
            if (lease != null && !writesStarted) {
                releaseImportLease(idemKey, lease);
            }
            throw ex;
        }
    }

    /**
     * Audit fix M5: takes the import lease for this attempt, or classifies why
     * not. Returns the lease when this attempt may execute, or null when Redis
     * is unreachable and the import proceeds unleased (fail-open, D-C4-16 —
     * the pre-M5 settled-only behavior). A key held by another attempt is a
     * 409: IDEMPOTENCY_KEY_REUSED for a different file, IDEMPOTENCY_IN_PROGRESS
     * for the same file still in flight.
     *
     * <p>Scope limit (audit §12.4 gate reading, stated plainly): the lease
     * makes concurrent same-key imports exactly-once under a healthy Redis.
     * It is NOT crash recovery — if the holder dies after some rows were
     * created, the lease is left to expire (120s) and a same-key retry after
     * the TTL may re-execute the file. No exactly-once claim is made there;
     * a persistent import-operation record was deliberately not built.
     */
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
            // Redis answered the SET NX (key held) but not the read — treat the
            // key as in flight rather than risk a second execution.
            log.warn("import idempotency lease peek failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease_peek").increment();
            throw new BizException(409, "IDEMPOTENCY_IN_PROGRESS");
        }
        if (ImportIdempotencyLease.isPending(current)) {
            if (!fileFingerprint.equals(ImportIdempotencyLease.pendingFingerprint(current))) {
                throw idempotencyReused();
            }
            throw new BizException(409, "IDEMPOTENCY_IN_PROGRESS");
        }
        // The holder settled between the replay check above and this acquire:
        // answer from the settled value (replay, or 409 on a fingerprint clash).
        ImportResponse replayed = replayIdempotentImport(idemKey, fileFingerprint);
        if (replayed != null) {
            // The import already ran to completion under this key; its outcome
            // is the answer, and this attempt holds no lease to settle with.
            throw new LeaseAlreadySettled(replayed);
        }
        // The previous holder's lease expired in the gap (or the value was a
        // stale leftover): one retry of the acquire, then report in-progress.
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

    /** Control-flow carrier: the key settled while this attempt was acquiring
     * its lease, so the stored outcome — not an execution — is the response. */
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

    /**
     * Batch 3b: the stored import outcome for a key, or null on a miss. A stored
     * fingerprint that differs from this file's is a 409 IDEMPOTENCY_KEY_REUSED.
     * Every Redis/JSON failure is a miss (fail-open, D-C4-16): the import then
     * simply runs again instead of erroring.
     */
    private ImportResponse replayIdempotentImport(String idemKey, String fileFingerprint) {
        String stored;
        try {
            stored = stringRedisTemplate.opsForValue().get(idemKey);
        } catch (Exception ex) {
            log.warn("import idempotency read failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_get").increment();
            return null;
        }
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (ImportIdempotencyLease.isPending(stored)) {
            // M5: an in-flight lease is not a settled outcome — the lease
            // step classifies it (same file: in progress; different: reused).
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
                // M5: CAS settle — only this attempt's own pending value may be
                // replaced. Losing the CAS means the lease expired mid-import
                // and a newer attempt owns the key now: its value wins and this
                // outcome is simply not stored (the rows are already committed).
                if (!importLease.settle(idemKey, lease, json, ttl)) {
                    log.warn("import idempotency lease lost before settle for {}", idemKey);
                    meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_lease_lost").increment();
                }
            } else {
                stringRedisTemplate.opsForValue().set(idemKey, json, ttl);
            }
        } catch (Exception ex) {
            // fail-open (D-C4-16): the import already committed; a same-key retry
            // during the outage just imports again.
            log.warn("import idempotency settle failed for {}: {}", idemKey, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_import_settle").increment();
        }
    }

    /** Maps one parsed record onto the create contract. Rejects are BizExceptions so a
     * bad cell becomes a failure ROW, never a 500. Values are never logged (the
     * access_password column especially, D-C3-25). */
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

    /** null = the header has no such column (or this record is shorter than the header). */
    private static String cell(CsvImportParser.CsvRow row, Map<String, Integer> columns, String name) {
        Integer index = columns.get(name);
        if (index == null || index >= row.cells().size()) {
            return null;
        }
        return row.cells().get(index);
    }

    /** Spring constraint messages leak SQL/DDL detail; the BizException messages are
     * already the short 400-style strings (and never echo the blocked domain). */
    private static String rowReason(Exception ex) {
        if (ex instanceof DataIntegrityViolationException) {
            return "row violates a database constraint";
        }
        return ex.getMessage();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ShortLinkDetail detail(String code) {
        return toDetailWithVariants(getOwnedLink(code));
    }

    public ShortLinkDetail update(String code, UpdateShortLinkRequest request) {
        rejectSmuggledAttribution(request.getUnknown());
        boolean hasUrl = request.getOriginalUrl() != null && !request.getOriginalUrl().isBlank();
        boolean clearPassword = Boolean.TRUE.equals(request.getClearAccessPassword());
        boolean setPassword = request.getAccessPassword() != null && !request.getAccessPassword().isBlank();
        Map<String, String> utm = UtmMerger.canonical(request.getUtmSource(), request.getUtmMedium(),
                request.getUtmCampaign(), request.getUtmTerm(), request.getUtmContent());
        if (!hasUrl && request.getTitle() == null && request.getExpireAt() == null
                && !clearPassword && !setPassword && utm.isEmpty() && request.getVariants() == null
                && request.getTags() == null) {
            throw new BizException("nothing to update");
        }
        if (clearPassword && setPassword) {
            throw new BizException("accessPassword and clearAccessPassword are mutually exclusive");
        }
        if (request.getExpireAt() != null && !request.getExpireAt().isAfter(LocalDateTime.now())) {
            throw new BizException("expireAt must be in the future");
        }
        // D-C3-7: validate the replacement set before ANY write (whole-set semantics,
        // D-C3-6: null = untouched, [] = clear back to single-target).
        List<LinkVariant> replacement = request.getVariants() == null
                ? null : validateVariants(request.getVariants());
        String normalizedTags = request.getTags() == null ? null : LinkTags.normalize(request.getTags());
        String passwordHash = setPassword ? encodeAccessPassword(request.getAccessPassword()) : null;
        ShortLink owned = getOwnedLink(code);
        long actor = requireUser().getUserId();
        ShortLinkDetail updated = transactionTemplate.execute(status -> {
            ShortLink link = lockLink(owned);
            checkVersion(request.getExpectedVersion(), link);
            boolean changesTarget = hasUrl || !utm.isEmpty();
            String effectiveUrl = link.getOriginalUrl();
            if (changesTarget) {
                effectiveUrl = mergeUtm(hasUrl ? request.getOriginalUrl().trim() : effectiveUrl, utm);
                LinkValidations.requireHttpUrl(effectiveUrl);
                rejectBlockedTarget(effectiveUrl);
            }
            shortLinkMapper.update(null, new LambdaUpdateWrapper<ShortLink>()
                    .eq(ShortLink::getId, link.getId())
                    .set(changesTarget, ShortLink::getOriginalUrl, effectiveUrl)
                    .set(request.getTitle() != null, ShortLink::getTitle, request.getTitle())
                    .set(request.getTags() != null, ShortLink::getTags, normalizedTags)
                    .set(request.getExpireAt() != null, ShortLink::getExpireAt, request.getExpireAt())
                    .set(clearPassword || setPassword, ShortLink::getAccessPasswordHash, passwordHash)
                    .set(ShortLink::getLinkVersion, link.getLinkVersion() + 1)
                    .set(ShortLink::getUpdatedAt, LocalDateTime.now()));
            if (replacement != null) {
                replaceVariants(link, replacement);
            }
            return recordVersion(link.getId(), actor, Operation.PATCH, null);
        });
        invalidateAfterWrite(code, updated.getOriginalUrl());
        return updated;
    }

    private ShortLink lockLink(ShortLink owned) {
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>()
                .eq(ShortLink::getId, owned.getId()).last("FOR UPDATE"));
        if (link == null) {
            throw new BizException(404, "short link not found");
        }
        return link;
    }

    private static void checkVersion(Long expectedVersion, ShortLink current) {
        if (expectedVersion != null && !expectedVersion.equals(current.getLinkVersion())) {
            throw new LinkVersionConflict(current.getLinkVersion());
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LinkPreviewResponse preview(String code, LinkPreviewRequest request) {
        ShortLink owned = getOwnedLink(code);
        if (request.draft() != null && request.version() != null) {
            throw new BizException("select either a draft or a published version");
        }
        if (!MatchRule.DEVICES.contains(request.device()) || !MatchRule.OS_VALUES.contains(request.os())) {
            throw new BizException("unsupported preview device or operating system");
        }

        Long version = null;
        String originalUrl;
        List<LinkVariant> variants;
        if (request.draft() != null) {
            originalUrl = request.draft().originalUrl().trim();
            LinkValidations.requireHttpUrl(originalUrl);
            rejectBlockedTarget(originalUrl);
            variants = validateVariants(request.draft().variants());
        } else {
            version = request.version() == null ? owned.getLinkVersion() : request.version();
            Snapshot snapshot = versionHistory.get(owned, version);
            originalUrl = snapshot.originalUrl();
            variants = routeVariants(snapshot);
        }

        var selection = MatchRule.selectCandidates(variants, request.device(), request.os(),
                MatchRule.primaryTag(request.language()), request.at().toInstant());
        if (selection.candidates().isEmpty()) {
            return new LinkPreviewResponse(version, originalUrl, LinkPreviewResponse.Fallback.SINGLE_TARGET,
                    List.of());
        }
        int totalWeight = selection.candidates().stream().mapToInt(LinkVariant::getWeight).sum();
        var candidates = selection.candidates().stream()
                .map(v -> new LinkPreviewResponse.Candidate(v.getVariantKey(), v.getTargetUrl(),
                        v.getWeight(), (double) v.getWeight() / totalWeight))
                .toList();
        return new LinkPreviewResponse(version, originalUrl,
                selection.fallbackToAll() ? LinkPreviewResponse.Fallback.NO_MATCH_USE_ALL : null, candidates);
    }

    public List<Snapshot> versions(String code, Long beforeVersion) {
        return versionHistory.list(getOwnedLink(code), beforeVersion);
    }

    public Snapshot version(String code, long version) {
        return versionHistory.get(getOwnedLink(code), version);
    }

    public ShortLinkDetail rollback(String code, long sourceVersion, long expectedVersion) {
        ShortLink owned = getOwnedLink(code);
        long actor = requireUser().getUserId();
        ShortLinkDetail restored = transactionTemplate.execute(status -> {
            ShortLink link = lockLink(owned);
            checkVersion(expectedVersion, link);
            Snapshot source = versionHistory.get(link, sourceVersion);
            LinkValidations.requireHttpUrl(source.originalUrl());
            rejectBlockedTarget(source.originalUrl());
            var specs = source.variants().stream().map(view -> {
                var spec = new VariantSpec();
                spec.setKey(view.key());
                spec.setUrl(view.url());
                spec.setWeight(view.weight());
                spec.setMatchRule(view.matchRule());
                return spec;
            }).toList();
            List<LinkVariant> replacement = validateVariants(specs);
            shortLinkMapper.update(null, new LambdaUpdateWrapper<ShortLink>()
                    .eq(ShortLink::getId, link.getId())
                    .set(ShortLink::getOriginalUrl, source.originalUrl())
                    .set(ShortLink::getLinkVersion, link.getLinkVersion() + 1)
                    .set(ShortLink::getUpdatedAt, LocalDateTime.now()));
            replaceVariants(link, replacement);
            return recordVersion(link.getId(), actor, Operation.ROLLBACK, sourceVersion);
        });
        invalidateAfterWrite(code, restored.getOriginalUrl());
        return restored;
    }

    private ShortLinkDetail recordVersion(long linkId, long actor, Operation operation, Long sourceVersion) {
        ShortLink current = shortLinkMapper.selectById(linkId);
        ShortLinkDetail detail = toDetailWithVariants(current);
        versionHistory.append(current, detail.getVariants(), actor, operation, sourceVersion);
        return detail;
    }

    public void disable(String code) {
        setStatus(code, 0);
    }

    public void enable(String code) {
        setStatus(code, 1);
    }

    private void setStatus(String code, int status) {
        ShortLink owned = getOwnedLink(code);
        long actor = requireUser().getUserId();
        transactionTemplate.executeWithoutResult(tx -> {
            ShortLink link = lockLink(owned);
            shortLinkMapper.update(null, new LambdaUpdateWrapper<ShortLink>()
                    .eq(ShortLink::getId, link.getId())
                    .set(ShortLink::getStatus, status)
                    .set(ShortLink::getUpdatedAt, LocalDateTime.now())
                    .set(ShortLink::getLinkVersion, link.getLinkVersion() + 1));
            recordVersion(link.getId(), actor, status == 1 ? Operation.ENABLE : Operation.DISABLE, null);
        });
        invalidateAfterWrite(code, null);
    }

    /** Logical delete: the code stays reserved (uk_code) and cannot be reused.
     * C3-N3: variants are hard rows (no logical-delete column) — they must not outlive
     * the link, so both deletes commit as one unit; cache evictions stay outside. */
    public void delete(String code) {
        ShortLink link = getOwnedLink(code);
        transactionTemplate.executeWithoutResult(status -> {
            if (shortLinkMapper.deleteById(link.getId()) == 0) {
                throw new BizException(404, "short link not found");
            }
            variantMapper.delete(new LambdaQueryWrapper<LinkVariant>()
                    .eq(LinkVariant::getLinkId, link.getId()));
        });
        invalidateAfterWrite(code, null);
    }

    private void invalidateAfterWrite(String code, String originalUrl) {
        if (originalUrl == null) {
            evictCache(code);
        } else {
            cacheUrl(code, originalUrl);
        }
        scheduleStaleClear(code);
        cacheBus.publishL1Invalidate(code);
    }

    /**
     * GET navigation: shared gate chain, then B2 classification — prefetch/preview-bot
     * jumps get the same 302 with nothing recorded (HEAD contract), everything else
     * records the click synchronously and optionally publishes to MQ when enabled.
     */
    public RedirectOutcome resolveForGet(String code, HttpServletRequest request) {
        RedirectOutcome outcome = resolveTarget(code, request, true);
        if (outcome instanceof RedirectOutcome.Redirect redirect) {
            Optional<ClickFilter.SkipReason> skip = clickFilter.classify(request);
            if (skip.isPresent()) {
                meterRegistry.counter("linkforge.click.skipped", "reason", skip.get().tag()).increment();
                return redirect;
            }
            try {
                clickRecordService.recordClick(redirect.link(), request, redirect.variantKey());
            } catch (DataAccessException ex) {
                // fail-open (D-C5-1/6): the 302 must not depend on the click write; the tx
                // inside recordClick has already rolled back when we get here, so the catch
                // sits outside any transaction and the jump still counts as a redirect.
                meterRegistry.counter("linkforge.click.record.failopen").increment();
                log.warn("click record failed for {}: {}", code, ex.getClass().getSimpleName());
            }
            meterRegistry.counter("linkforge.redirects").increment();
        }
        return outcome;
    }

    /**
     * HEAD probe: same gate chain and verdicts, but never classifies, never records,
     * and never collapses the warn gate (?lf_continue is a GET affordance).
     */
    public RedirectOutcome resolveForProbe(String code, HttpServletRequest request) {
        return resolveTarget(code, request, false);
    }

    /** Each request checks current link state before selecting a versioned target. */
    private RedirectOutcome resolveTarget(String code, HttpServletRequest request,
                                          boolean warnContinueAllowed) {
        LinkForgeProperties.RateLimit rl = properties.getRateLimit();
        RateLimitDecision decision = rateLimiter.acquire(
                RateLimitKeys.sw(rl.getKeyPrefix(), "redirect:ip:" + ClientIps.resolve(request, rl.isTrustXff())),
                rl.getRedirectMax(), rl.getRedirectWindowSeconds());
        if (!decision.allowed()) {
            meterRegistry.counter("linkforge.ratelimit.rejected", "entry", "redirect").increment();
            throw new RateLimitedException(decision.retryAfterSeconds());
        }

        ActiveLink resolved = activeLink(code, true);
        ShortLink link = resolved.link();
        String originalUrl = link.getOriginalUrl();
        requireRenderableTarget(originalUrl);
        syncUrlCache(code, originalUrl, resolved.cachedUrl());

        // B9 gate on the ROW's target (row-authoritative, D-Bw345-21): a stale cache
        // entry must never mask what the DB says the link points at today.
        TargetPolicy.Verdict verdict = phishingPolicy.evaluate(link.getOriginalUrl(), false);
        if (verdict.action() == TargetPolicy.Action.BLOCK) {
            return blockedRedirect();
        }
        // A password edit applies to every request starting after the write commits.
        if (link.getAccessPasswordHash() != null
                && !linkAccessTokens.validate(accessCookie(request, code), link.getId(), code, link.getAccessPasswordHash())) {
            meterRegistry.counter("linkforge.link.locked").increment();
            return new RedirectOutcome.Locked(link);
        }
        RedirectOutcome warning = warnRedirect(code, originalUrl, verdict, request, warnContinueAllowed);
        if (warning != null) {
            return warning;
        }
        LinkVariant picked = pickVariant(link, request);
        if (picked == null) {
            return new RedirectOutcome.Redirect(link, originalUrl, null);
        }
        String target = picked.getTargetUrl();
        requireRenderableTarget(target);
        TargetPolicy.Verdict variantVerdict = phishingPolicy.evaluate(target, false);
        if (variantVerdict.action() == TargetPolicy.Action.BLOCK) {
            return blockedRedirect();
        }
        warning = warnRedirect(code, target, variantVerdict, request, warnContinueAllowed);
        return warning == null ? new RedirectOutcome.Redirect(link, target, picked.getVariantKey()) : warning;
    }

    private record ActiveLink(ShortLink link, String cachedUrl) {
    }

    private ActiveLink activeLink(String code, boolean checkUrlL1) {
        // A9: a negative Bloom answer is authoritative (code never created) — 404
        // before touching MySQL or Redis. False positives fall through below.
        if (!codeBloom.mightContain(code)) {
            meterRegistry.counter("linkforge.bloom.rejected").increment();
            throw new BizException(404, "short link not found");
        }
        // On redirects, check the process-local URL L1 first: a warm hit avoids both
        // the Redis absent probe and any post-DB L2 round-trip while still checking
        // the authoritative DB row below for status/expiry/password/version.
        String cachedUrl = checkUrlL1 ? urlLocalCache.getIfPresent(code) : null;
        if (cachedUrl == null || cachedUrl.isBlank()) {
            // B7 negative cache: stop repeat misses (deleted codes, Bloom false
            // positives, or Bloom disabled) before hitting MySQL.
            if (absentKnown(code)) {
                meterRegistry.counter("linkforge.cache.absent.hit").increment();
                throw new BizException(404, "short link not found");
            }
        }
        ShortLink link = rowLoader.load(code);
        if (link == null) {
            if (cachedUrl != null) {
                // Self-heal stale L1 if a remote delete invalidate was dropped.
                urlLocalCache.invalidate(code);
            }
            markAbsent(code);
            throw new BizException(404, "short link not found");
        }
        if (link.getStatus() == null || link.getStatus() != 1) {
            throw new BizException(404, "short link not found");
        }
        if (link.getExpireAt() != null && link.getExpireAt().isBefore(LocalDateTime.now())) {
            throw new BizException(410, "short link expired");
        }
        return new ActiveLink(link, cachedUrl);
    }

    /**
     * Reconciles the short-TTL URL L1 without redundant post-DB Redis traffic: warm L1
     * hits return immediately with zero Redis RTT, and L1-disabled mode skips post-DB
     * L2 calls completely. Only an L1 miss (while L1 is enabled) or a stale L1 mismatch
     * consults Redis L2 and backfills L1.
     */
    private void syncUrlCache(String code, String originalUrl, String cached) {
        if (Objects.equals(cached, originalUrl) || !properties.getL1().isEnabled()) {
            return;
        }
        if (cached == null || cached.isBlank()) {
            try {
                cached = stringRedisTemplate.opsForValue().get(CACHE_KEY_PREFIX + code);
            } catch (Exception ex) {
                log.warn("l2 read failed for {}: {}", code, ex.getMessage());
                meterRegistry.counter("linkforge.cache.failopen", "op", "l2_get").increment();
            }
            meterRegistry.counter("linkforge.cache.l2", "result",
                    Objects.equals(cached, originalUrl) ? "hit" : "miss").increment();
            if (Objects.equals(cached, originalUrl)) {
                urlLocalCache.put(code, originalUrl);
                return;
            }
        }
        cacheUrl(code, originalUrl);
    }

    private static void requireRenderableTarget(String url) {
        if (!LinkValidations.isRenderableUrl(url)) {
            throw new BizException(410, "short link target is invalid");
        }
    }

    private RedirectOutcome blockedRedirect() {
        meterRegistry.counter("linkforge.phishing.gate", "action", "block", "stage", "redirect").increment();
        return new RedirectOutcome.Blocked();
    }

    private RedirectOutcome warnRedirect(String code, String url, TargetPolicy.Verdict verdict,
                                         HttpServletRequest request, boolean warnContinueAllowed) {
        if (verdict.action() != TargetPolicy.Action.WARN) {
            return null;
        }
        if (warnContinueAllowed && "1".equals(request.getParameter("lf_continue"))) {
            meterRegistry.counter("linkforge.phishing.continue").increment();
            return null;
        }
        meterRegistry.counter("linkforge.phishing.gate", "action", "warn", "stage", "redirect").increment();
        return new RedirectOutcome.Warn(code, url, TargetPolicy.asciiHost(url));
    }

    private LinkVariant pickVariant(ShortLink link, HttpServletRequest request) {
        Snapshot snapshot = loadRoutingSnapshot(link);
        if (snapshot.variants().isEmpty()) {
            return null;
        }
        String userAgent = request.getHeader("User-Agent");
        List<LinkVariant> candidates = MatchRule.filterCandidates(routeVariants(snapshot),
                ClickDimensions.device(userAgent),
                ClickDimensions.os(userAgent),
                MatchRule.primaryTag(request.getHeader("Accept-Language")),
                Instant.now());
        return VariantPicker.pick(candidates, ThreadLocalRandom.current()::nextDouble);
    }

    /**
     * Immutable {@code (linkId, linkVersion)} snapshots are served from Caffeine L1 on
     * warm redirects (zero DB queries to {@code lf_link_version}) and coalesced via
     * {@link SingleFlight} on cold misses.
     */
    private Snapshot loadRoutingSnapshot(ShortLink link) {
        RoutingSnapshotCache.Key cacheKey = link.getId() != null && link.getLinkVersion() != null
                ? new RoutingSnapshotCache.Key(link.getId(), link.getLinkVersion())
                : null;
        if (cacheKey != null) {
            Snapshot cached = routingSnapshotCache.getIfPresent(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        String flightKey = link.getCode() + ":" + link.getLinkVersion();
        return singleFlight.run(flightKey, () -> {
            Snapshot loaded = versionHistory.routingSnapshot(link);
            if (cacheKey != null) {
                routingSnapshotCache.put(cacheKey, loaded);
            }
            return loaded;
        });
    }

    private static List<LinkVariant> routeVariants(Snapshot snapshot) {
        return snapshot.variants().stream().map(view -> {
            var variant = new LinkVariant();
            variant.setVariantKey(view.key());
            variant.setTargetUrl(view.url());
            variant.setWeight(view.weight());
            variant.setMatchRule(view.matchRule());
            return variant;
        }).toList();
    }

    /** B3: the unlock cookie for this code, or null when the request carries none. */
    private String accessCookie(HttpServletRequest request, String code) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String name = linkAccessTokens.cookieName(code);
        for (jakarta.servlet.http.Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public record UnlockResult(ShortLink link, String cookieValue) {
        public boolean unlocked() {
            return cookieValue != null;
        }

        public boolean protectedLink() {
            return link != null && link.getAccessPasswordHash() != null;
        }
    }

    /**
     * B3 unlock: Bloom/absent/row-state mirror the redirect path, then the two-tier
     * rate limit fires BEFORE BCrypt — brute force must never buy BCrypt CPU
     * (D-Bw345-34). Success issues the signed cookie; the caller renders the response.
     */
    public UnlockResult unlock(String code, String password, HttpServletRequest request) {
        ShortLink link = activeLink(code, false).link();
        LinkForgeProperties.LinkAccess cfg = properties.getLinkAccess();
        LinkForgeProperties.RateLimit rl = properties.getRateLimit();
        String ip = ClientIps.resolve(request, rl.isTrustXff());
        RateLimitDecision perIp = rateLimiter.acquire(
                RateLimitKeys.sw(rl.getKeyPrefix(), "unlock:code:" + code + ":ip:" + ip),
                cfg.getUnlockIpMax(), cfg.getUnlockWindowSeconds());
        if (!perIp.allowed()) {
            meterRegistry.counter("linkforge.link.unlock", "result", "rate_limited").increment();
            throw new RateLimitedException(perIp.retryAfterSeconds());
        }
        RateLimitDecision perCode = rateLimiter.acquire(
                RateLimitKeys.sw(rl.getKeyPrefix(), "unlock:code:" + code),
                cfg.getUnlockCodeMax(), cfg.getUnlockWindowSeconds());
        if (!perCode.allowed()) {
            meterRegistry.counter("linkforge.link.unlock", "result", "rate_limited").increment();
            throw new RateLimitedException(perCode.retryAfterSeconds());
        }
        if (link.getAccessPasswordHash() == null) {
            return new UnlockResult(link, null);
        }
        if (password == null || password.isBlank()
                || !passwordEncoder.matches(password, link.getAccessPasswordHash())) {
            meterRegistry.counter("linkforge.link.unlock", "result", "bad_password").increment();
            return new UnlockResult(link, null);
        }
        meterRegistry.counter("linkforge.link.unlock", "result", "ok").increment();
        return new UnlockResult(link,
                linkAccessTokens.issue(link.getId(), code, link.getAccessPasswordHash()));
    }

    /**
     * B9 create/update gate: a BLOCK verdict rejects with a 400 whose message never
     * echoes the listed domain (D-Bw345-21); a WARN verdict only counts.
     */
    private void rejectBlockedTarget(String url) {
        TargetPolicy.Verdict verdict = phishingPolicy.evaluate(url, true);
        if (verdict.action() == TargetPolicy.Action.BLOCK) {
            meterRegistry.counter("linkforge.phishing.gate", "action", "block", "stage", "create").increment();
            throw new BizException("target domain is not allowed by policy");
        }
        if (verdict.action() == TargetPolicy.Action.WARN) {
            meterRegistry.counter("linkforge.phishing.gate", "action", "warn", "stage", "create").increment();
        }
    }

    /** B3: BCrypt-encode an access password; 4-64 chars when present, null stays null. */
    private String encodeAccessPassword(String password) {
        if (password == null || password.isBlank()) {
            return null;
        }
        String trimmed = password.trim();
        if (trimmed.length() < 4 || trimmed.length() > 64) {
            throw new BizException("accessPassword must be 4-64 characters");
        }
        return passwordEncoder.encode(trimmed);
    }

    /** D-C3-7: same URL rules as create, plus the per-link caps; tenantId/linkId are
     * filled at insert time. */
    private List<LinkVariant> validateVariants(List<VariantSpec> specs) {
        if (specs.size() > MAX_VARIANTS) {
            throw new BizException("at most " + MAX_VARIANTS + " variants per link");
        }
        Set<String> keys = new HashSet<>();
        List<LinkVariant> rows = new ArrayList<>(specs.size());
        for (VariantSpec spec : specs) {
            if (!keys.add(spec.getKey())) {
                throw new BizException("variant keys must be unique within a link");
            }
            String url = spec.getUrl().trim();
            LinkValidations.requireHttpUrl(url);
            rejectBlockedTarget(url);
            LinkVariant row = new LinkVariant();
            row.setVariantKey(spec.getKey());
            row.setTargetUrl(url);
            row.setWeight(spec.getWeight());
            // Batch 3a: the match rule is parsed + domain-validated here (400 on any
            // defect) and stored verbatim; the redirect re-parses it leniently.
            row.setMatchRule(MatchRule.validate(spec.getMatchRule()));
            rows.add(row);
        }
        return rows;
    }

    private void insertVariants(ShortLink link, List<LinkVariant> variants) {
        LocalDateTime now = LocalDateTime.now();
        for (LinkVariant variant : variants) {
            variant.setTenantId(link.getTenantId());
            variant.setLinkId(link.getId());
            variant.setCreatedAt(now);
            variant.setUpdatedAt(now);
            variantMapper.insert(variant);
        }
    }

    private void replaceVariants(ShortLink link, List<LinkVariant> variants) {
        variantMapper.delete(new LambdaQueryWrapper<LinkVariant>().eq(LinkVariant::getLinkId, link.getId()));
        insertVariants(link, variants);
    }

    private static List<ShortLinkDetail.VariantView> toViews(List<LinkVariant> variants) {
        return variants.stream()
                .map(v -> new ShortLinkDetail.VariantView(v.getVariantKey(), v.getTargetUrl(),
                        v.getWeight(), v.getMatchRule()))
                .toList();
    }

    /** D-C1-6/7: write-time merge; a merge past the 2048 column cap is a 400, never a DB error. */
    private static String mergeUtm(String url, Map<String, String> utm) {
        String merged = UtmMerger.merge(url, utm);
        if (merged == null) {
            throw new BizException(400, "merged originalUrl exceeds 2048");
        }
        return merged;
    }

    private static void rejectSmuggledAttribution(Map<String, Object> unknown) {
        for (String name : unknown.keySet()) {
            if (UTM_PREFIX.matcher(name).lookingAt()
                    || CLICK_ATTRIBUTION_IDS.contains(name.toLowerCase(Locale.ROOT))) {
                throw new BizException(400, "unknown attribution parameter: " + name);
            }
        }
    }

    /** C1 wave B: material opened by share signature bypasses ownership (the signature
     * IS the owner's consent) but the code must still exist — 404 without an identity. */
    public ShortLink requireExisting(String code) {
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
        if (link == null) {
            throw new BizException(404, "short link not found");
        }
        return link;
    }

    ShortLink getOwnedLink(String code) {
        AuthUser user = requireUser();
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
        if (isTenantWide(user)) {
            if (link == null || !Objects.equals(link.getTenantId(), user.getTenantId())) {
                throw new BizException(404, "short link not found");
            }
            return link;
        }
        if (link == null || !Objects.equals(link.getTenantId(), user.getTenantId())
                || link.getCreatedBy() == null || !link.getCreatedBy().equals(user.getUserId())) {
            throw new BizException(404, "short link not found");
        }
        return link;
    }

    /** D-C1-12: a TENANT-scope key sees the whole tenant; JWT and USER keys stay per-creator. */
    private static boolean isTenantWide(AuthUser user) {
        return "TENANT".equals(user.getApiKeyScope());
    }

    private static AuthUser requireUser() {
        AuthUser user = UserContext.get();
        if (user == null) {
            throw new BizException(401, "unauthorized");
        }
        return user;
    }

    /** B-wave1 D-Bw1-5: TTL = base + uniform [0, jitter] (upward only); jitter<=0 degenerates to base. */
    static long jitteredTtlSeconds(long baseSeconds, long jitterSeconds) {
        if (jitterSeconds <= 0) {
            return baseSeconds;
        }
        return baseSeconds + ThreadLocalRandom.current().nextLong(jitterSeconds + 1);
    }

    private boolean absentKnown(String code) {
        if (properties.getShortLink().getAbsentTtlSeconds() <= 0) {
            return false;
        }
        try {
            return ABSENT_SENTINEL.equals(stringRedisTemplate.opsForValue().get(ABSENT_KEY_PREFIX + code));
        } catch (Exception ex) {
            // fail-open: a broken probe must not break redirects (Bw1 D-Bw1-12)
            log.warn("absent probe failed for {}: {}", code, ex.getMessage());
            return false;
        }
    }

    private void markAbsent(String code) {
        if (properties.getShortLink().getAbsentTtlSeconds() <= 0) {
            return;
        }
        long ttl = jitteredTtlSeconds(properties.getShortLink().getAbsentTtlSeconds(),
                properties.getShortLink().getAbsentTtlJitterSeconds());
        try {
            stringRedisTemplate.opsForValue().set(ABSENT_KEY_PREFIX + code, ABSENT_SENTINEL, ttl, TimeUnit.SECONDS);
            meterRegistry.counter("linkforge.cache.absent.put").increment();
        } catch (Exception ex) {
            log.warn("absent write failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "absent_mark").increment();
        }
    }

    private void clearAbsent(String code) {
        if (properties.getShortLink().getAbsentTtlSeconds() <= 0) {
            return;
        }
        try {
            stringRedisTemplate.delete(ABSENT_KEY_PREFIX + code);
        } catch (Exception ex) {
            log.warn("absent clear failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "absent_clear").increment();
        }
    }

    private void cacheUrl(String code, String url) {
        long ttl = jitteredTtlSeconds(properties.getShortLink().getCacheTtlSeconds(),
                properties.getShortLink().getCacheTtlJitterSeconds());
        urlLocalCache.put(code, url);
        try {
            stringRedisTemplate.opsForValue().set(CACHE_KEY_PREFIX + code, url, ttl, TimeUnit.SECONDS);
        } catch (Exception ex) {
            // fail-open (D-C4-15): L1 already holds the value; Redis warm-up waits for the next read
            log.warn("l2 write failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "l2_set").increment();
        }
    }

    private void evictCache(String code) {
        urlLocalCache.invalidate(code);
        try {
            stringRedisTemplate.delete(CACHE_KEY_PREFIX + code);
        } catch (Exception ex) {
            // fail-open (D-C4-15): a stale L2 entry ages out at its TTL — the missed delete
            // must not fail the update/disable/delete the caller is committing
            log.warn("l2 evict failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "l2_delete").increment();
        }
    }

    private void scheduleStaleClear(String code) {
        evictor.schedule(() -> {
            try {
                evictCache(code);
            } catch (Exception ex) {
                log.warn("delayed cache clear failed for {}: {}", code, ex.getMessage());
            }
        }, STALE_WRITEBACK_CLEAR_MS, TimeUnit.MILLISECONDS);
    }

    /** Single-link read views (detail and the update response) fill variants; list/table rows keep them null. */
    private ShortLinkDetail toDetailWithVariants(ShortLink link) {
        ShortLinkDetail detail = toDetail(link);
        List<LinkVariant> variants = variantMapper.selectByLinkId(link.getId());
        if (!variants.isEmpty()) {
            detail.setVariants(toViews(variants));
        }
        return detail;
    }

    /** List/table rows keep variants null; single-link views go through {@link #toDetailWithVariants(ShortLink)}. */
    private static ShortLinkDetail toDetail(ShortLink link) {
        return new ShortLinkDetail(link.getId(), link.getCode(), link.getOriginalUrl(), link.getTitle(),
                link.getStatus(), link.getExpireAt(), link.getCreatedAt(), link.getUpdatedAt(),
                link.getAccessPasswordHash() != null, null, LinkTags.split(link.getTags()), link.getLinkVersion());
    }
}
