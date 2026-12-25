package com.linkforge.link.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.linkforge.common.exception.BizException;
import com.linkforge.common.exception.RateLimitedException;
import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RateLimitKeys;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.common.result.PageResponse;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.dto.CreateShortLinkRequest;
import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.link.dto.ShortLinkDetail;
import com.linkforge.link.dto.UpdateShortLinkRequest;
import com.linkforge.link.dto.VariantSpec;
import com.linkforge.link.entity.LinkVariant;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.mapper.LinkVariantMapper;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.link.service.LinkVersionHistory.Operation;
import com.linkforge.link.support.CacheBus;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.link.support.CsvFormat;
import com.linkforge.link.support.LinkTags;
import com.linkforge.link.support.LinkValidations;
import com.linkforge.link.support.MatchRule;
import com.linkforge.link.support.PhishingPolicy;
import com.linkforge.link.support.ShortCodes;
import com.linkforge.link.support.TargetPolicy;
import com.linkforge.link.support.UrlLocalCache;
import com.linkforge.link.support.UtmMerger;
import com.linkforge.security.AuthUser;
import com.linkforge.security.UserContext;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Link lifecycle CRUD, tag/keyword filtering, CSV export, ownership checks,
 * validation helpers, and post-write cache invalidation (including graceful
 * shutdown of the delayed cache eviction executor).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShortLinkCrudService {

    static final String CACHE_KEY_PREFIX = "linkforge:code:";
    static final String ABSENT_KEY_PREFIX = "linkforge:absent:";
    static final String ABSENT_SENTINEL = "1";
    private static final int CODE_ATTEMPTS = 16;
    private static final long STALE_WRITEBACK_CLEAR_MS = 1000;
    /** D-C3-7: hard cap on variants per link. */
    private static final int MAX_VARIANTS = 10;

    private final ShortLinkMapper shortLinkMapper;
    private final LinkVariantMapper variantMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final LinkForgeProperties properties;
    private final RedisRateLimiter rateLimiter;
    private final MeterRegistry meterRegistry;
    private final CodeBloomFilter codeBloom;
    private final CacheBus cacheBus;
    private final UrlLocalCache urlLocalCache;
    private final PhishingPolicy phishingPolicy;
    private final TransactionTemplate transactionTemplate;
    private final PasswordEncoder passwordEncoder;
    private final LinkVersionHistory versionHistory;
    private final LinkCreateIdempotency createIdempotency;

    private final ScheduledExecutorService evictor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cache-evictor");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdownEvictor() {
        evictor.shutdownNow();
    }

    boolean isEvictorShutdown() {
        return evictor.isShutdown();
    }

    public CreateShortLinkResponse create(CreateShortLinkRequest request, String idempotencyKey) {
        AuthUser user = requireUser();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            enforceCreateRate(user);
            LinkValidations.rejectSmuggledAttribution(request.getUnknown());
            return doCreate(request, user);
        }

        LinkValidations.rejectSmuggledAttribution(request.getUnknown());
        String keyHash = LinkCreateIdempotency.sha256Hex(idempotencyKey);
        String fingerprint = LinkCreateIdempotency.fingerprint(request, properties.getIdempotency().getPepper());
        var committed = createIdempotency.find(user, keyHash);
        if (committed != null) {
            return replayCreateResult(committed, fingerprint);
        }

        String legacyKey = properties.getRateLimit().getKeyPrefix() + "idem:" + user.getUserId() + ":" + idempotencyKey;
        CreateShortLinkResponse legacy = LinkCreateIdempotency.replayLegacyCreate(
                stringRedisTemplate, shortLinkMapper, meterRegistry, legacyKey, user, request, fingerprint);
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

    CreateShortLinkResponse doCreate(CreateShortLinkRequest request, AuthUser user) {
        PreparedCreate prepared = prepareCreate(request, user);
        CreateShortLinkResponse response = transactionTemplate.execute(status -> insertLink(prepared));
        return publishCreatedLink(response);
    }

    public PageResponse<ShortLinkDetail> list(int page, int size, String keyword, String tag) {
        AuthUser user = requireUser();
        return pageOwn(user, Math.max(1, page), size < 1 || size > 100 ? 20 : size, keyword, tag);
    }

    public PageResponse<ShortLinkDetail> pageOwn(AuthUser user, long current, long pageSize,
                                                 String keyword, String tag) {
        LambdaQueryWrapper<ShortLink> query = new LambdaQueryWrapper<ShortLink>()
                .eq(ShortLink::getTenantId, user.getTenantId())
                .orderByDesc(ShortLink::getId);
        if (!isTenantWide(user)) {
            query.eq(ShortLink::getCreatedBy, user.getUserId());
        }
        applyFilters(query, keyword, tag);
        Page<ShortLink> result = shortLinkMapper.selectPage(new Page<>(current, pageSize), query);
        List<ShortLinkDetail> records = result.getRecords().stream().map(ShortLinkCrudService::toDetail).toList();
        return new PageResponse<>(records, result.getTotal(), result.getCurrent(), result.getSize(), result.getPages());
    }

    /** CSV of every own link (optionally keyword/tag filtered), capped at 10k rows; BOM for Excel UTF-8. */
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ShortLinkDetail getDetail(String code) {
        return toDetailWithVariants(getOwnedLink(code));
    }

    public ShortLinkDetail update(String code, UpdateShortLinkRequest request) {
        LinkValidations.rejectSmuggledAttribution(request.getUnknown());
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
                effectiveUrl = LinkValidations.mergeUtm(hasUrl ? request.getOriginalUrl().trim() : effectiveUrl, utm);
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

    public void disable(String code) {
        setStatus(code, 0);
    }

    public void enable(String code) {
        setStatus(code, 1);
    }

    /** Logical delete: code stays reserved (uk_code); hard-deleted variants commit atomically. */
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

    public ShortLink requireExisting(String code) {
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
        if (link == null) {
            throw new BizException(404, "short link not found");
        }
        return link;
    }

    public ShortLink getOwnedLink(String code) {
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

    ShortLink lockLink(ShortLink owned) {
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>()
                .eq(ShortLink::getId, owned.getId()).last("FOR UPDATE"));
        if (link == null) {
            throw new BizException(404, "short link not found");
        }
        return link;
    }

    static void checkVersion(Long expectedVersion, ShortLink current) {
        if (expectedVersion != null && !expectedVersion.equals(current.getLinkVersion())) {
            throw new LinkVersionConflict(current.getLinkVersion());
        }
    }

    ShortLinkDetail recordVersion(long linkId, long actor, Operation operation, Long sourceVersion) {
        ShortLink current = shortLinkMapper.selectById(linkId);
        ShortLinkDetail detail = toDetailWithVariants(current);
        versionHistory.append(current, detail.getVariants(), actor, operation, sourceVersion);
        return detail;
    }

    void rejectBlockedTarget(String url) {
        TargetPolicy.Verdict verdict = phishingPolicy.evaluate(url, true);
        if (verdict.action() == TargetPolicy.Action.BLOCK) {
            meterRegistry.counter("linkforge.phishing.gate", "action", "block", "stage", "create").increment();
            throw new BizException("target domain is not allowed by policy");
        }
        if (verdict.action() == TargetPolicy.Action.WARN) {
            meterRegistry.counter("linkforge.phishing.gate", "action", "warn", "stage", "create").increment();
        }
    }

    List<LinkVariant> validateVariants(List<VariantSpec> specs) {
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
            row.setMatchRule(MatchRule.validate(spec.getMatchRule()));
            rows.add(row);
        }
        return rows;
    }

    void replaceVariants(ShortLink link, List<LinkVariant> variants) {
        variantMapper.delete(new LambdaQueryWrapper<LinkVariant>().eq(LinkVariant::getLinkId, link.getId()));
        insertVariants(link, variants);
    }

    void invalidateAfterWrite(String code, String originalUrl) {
        if (originalUrl == null) {
            evictCache(code);
        } else {
            cacheUrl(code, originalUrl);
        }
        scheduleStaleClear(code);
        cacheBus.publishL1Invalidate(code);
    }

    static AuthUser requireUser() {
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

    private record CreateAttempt(CreateShortLinkResponse response, boolean created) {}

    private record PreparedCreate(ShortLink link, String customCode, List<LinkVariant> variants) {}

    private static CreateShortLinkResponse replayCreateResult(LinkCreateIdempotency.Result result, String fingerprint) {
        if (!result.fingerprint().equals(fingerprint)) {
            throw LinkCreateIdempotency.idempotencyReused();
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

    private PreparedCreate prepareCreate(CreateShortLinkRequest request, AuthUser user) {
        String url = LinkValidations.mergeUtm(request.getOriginalUrl().trim(), UtmMerger.canonical(request.getUtmSource(),
                request.getUtmMedium(), request.getUtmCampaign(), request.getUtmTerm(), request.getUtmContent()));
        LinkValidations.requireHttpUrl(url);
        rejectBlockedTarget(url);
        if (request.getExpireAt() != null && !request.getExpireAt().isAfter(LocalDateTime.now())) {
            throw new BizException("expireAt must be in the future");
        }
        List<LinkVariant> variants = request.getVariants() == null
                ? List.of() : validateVariants(request.getVariants());
        String customCode = request.getCustomCode() == null ? null : request.getCustomCode().trim();
        if (customCode != null && !customCode.isEmpty()) {
            LinkValidations.requireValidCustomCode(customCode);
        }
        String passwordHash = encodeAccessPassword(request.getAccessPassword());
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
            log.warn("l2 write failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "l2_set").increment();
        }
    }

    private void evictCache(String code) {
        urlLocalCache.invalidate(code);
        try {
            stringRedisTemplate.delete(CACHE_KEY_PREFIX + code);
        } catch (Exception ex) {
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

    private ShortLinkDetail toDetailWithVariants(ShortLink link) {
        ShortLinkDetail detail = toDetail(link);
        List<LinkVariant> variants = variantMapper.selectByLinkId(link.getId());
        if (!variants.isEmpty()) {
            detail.setVariants(toViews(variants));
        }
        return detail;
    }

    private static ShortLinkDetail toDetail(ShortLink link) {
        return new ShortLinkDetail(link.getId(), link.getCode(), link.getOriginalUrl(), link.getTitle(),
                link.getStatus(), link.getExpireAt(), link.getCreatedAt(), link.getUpdatedAt(),
                link.getAccessPasswordHash() != null, null, LinkTags.split(link.getTags()), link.getLinkVersion());
    }

    private static List<ShortLinkDetail.VariantView> toViews(List<LinkVariant> variants) {
        return variants.stream()
                .map(v -> new ShortLinkDetail.VariantView(v.getVariantKey(), v.getTargetUrl(),
                        v.getWeight(), v.getMatchRule()))
                .toList();
    }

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

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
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

    private static boolean isTenantWide(AuthUser user) {
        return "TENANT".equals(user.getApiKeyScope());
    }
}
