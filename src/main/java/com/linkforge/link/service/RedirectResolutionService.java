package com.linkforge.link.service;

import com.linkforge.common.exception.BizException;
import com.linkforge.common.exception.RateLimitedException;
import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RateLimitKeys;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.common.util.ClientIps;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.entity.LinkVariant;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import com.linkforge.link.support.ClickFilter;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.link.support.LinkAccessTokens;
import com.linkforge.link.support.LinkValidations;
import com.linkforge.link.support.MatchRule;
import com.linkforge.link.support.PhishingPolicy;
import com.linkforge.link.support.RoutingSnapshotCache;
import com.linkforge.link.support.ShortLinkRowLoader;
import com.linkforge.link.support.SingleFlight;
import com.linkforge.link.support.TargetPolicy;
import com.linkforge.link.support.UrlLocalCache;
import com.linkforge.link.support.VariantPicker;
import com.linkforge.stats.service.ClickRecordService;
import com.linkforge.stats.support.ClickDimensions;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Redirect hot path: Bloom / L1 / negative-cache / DB row lookup, versioned
 * routing snapshot resolution via {@link RoutingSnapshotCache} + {@link SingleFlight},
 * variant selection, phishing and password gates, unlock, and fail-open click recording.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RedirectResolutionService {

    private final StringRedisTemplate stringRedisTemplate;
    private final LinkForgeProperties properties;
    private final ClickRecordService clickRecordService;
    private final RedisRateLimiter rateLimiter;
    private final MeterRegistry meterRegistry;
    private final CodeBloomFilter codeBloom;
    private final SingleFlight<String, Snapshot> singleFlight;
    private final ShortLinkRowLoader rowLoader;
    private final UrlLocalCache urlLocalCache;
    private final RoutingSnapshotCache routingSnapshotCache;
    private final ClickFilter clickFilter;
    private final PhishingPolicy phishingPolicy;
    private final LinkAccessTokens linkAccessTokens;
    private final PasswordEncoder passwordEncoder;
    private final LinkVersionHistory versionHistory;

    /**
     * GET navigation: shared gate chain, then B2 classification — prefetch/preview-bot
     * jumps get the same 302 with nothing recorded, everything else records the click
     * fail-open and counts as a redirect.
     */
    public RedirectOutcome resolveRedirect(String code, HttpServletRequest request) {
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
                // fail-open (D-C5-1/6): the 302 must not depend on the click write.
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
    public RedirectOutcome resolveHead(String code, HttpServletRequest request) {
        return resolveTarget(code, request, false);
    }

    /**
     * B3 unlock: Bloom/absent/row-state mirror the redirect path, then the two-tier
     * rate limit fires BEFORE BCrypt — brute force must never buy BCrypt CPU.
     */
    public ShortLinkService.UnlockResult unlock(String code, String password, HttpServletRequest request) {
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
            return new ShortLinkService.UnlockResult(link, null);
        }
        String normalized = password == null ? "" : password.trim();
        if (normalized.isEmpty()
                || !passwordEncoder.matches(normalized, link.getAccessPasswordHash())) {
            meterRegistry.counter("linkforge.link.unlock", "result", "bad_password").increment();
            return new ShortLinkService.UnlockResult(link, null);
        }
        meterRegistry.counter("linkforge.link.unlock", "result", "ok").increment();
        return new ShortLinkService.UnlockResult(link,
                linkAccessTokens.issue(link.getId(), code, link.getAccessPasswordHash()));
    }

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

        // B9 gate on the ROW's target (row-authoritative, D-Bw345-21).
        TargetPolicy.Verdict verdict = phishingPolicy.evaluate(link.getOriginalUrl(), false);
        if (verdict.action() == TargetPolicy.Action.BLOCK) {
            return blockedRedirect();
        }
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

    private record ActiveLink(ShortLink link, String cachedUrl) {}

    private ActiveLink activeLink(String code, boolean checkUrlL1) {
        if (!codeBloom.mightContain(code)) {
            meterRegistry.counter("linkforge.bloom.rejected").increment();
            throw new BizException(404, "short link not found");
        }
        String cachedUrl = checkUrlL1 ? urlLocalCache.getIfPresent(code) : null;
        if (cachedUrl == null || cachedUrl.isBlank()) {
            if (absentKnown(code)) {
                meterRegistry.counter("linkforge.cache.absent.hit").increment();
                throw new BizException(404, "short link not found");
            }
        }
        ShortLink link = rowLoader.load(code);
        if (link == null) {
            if (cachedUrl != null) {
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

    private void syncUrlCache(String code, String originalUrl, String cached) {
        if (Objects.equals(cached, originalUrl) || !properties.getL1().isEnabled()) {
            return;
        }
        if (cached == null || cached.isBlank()) {
            try {
                cached = stringRedisTemplate.opsForValue().get(ShortLinkCrudService.CACHE_KEY_PREFIX + code);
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
        List<LinkVariant> candidates = MatchRule.filterCandidates(LinkRoutingVersionService.routeVariants(snapshot),
                ClickDimensions.device(userAgent),
                ClickDimensions.os(userAgent),
                MatchRule.primaryTag(request.getHeader("Accept-Language")),
                Instant.now());
        return VariantPicker.pick(candidates, ThreadLocalRandom.current()::nextDouble);
    }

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

    private String accessCookie(HttpServletRequest request, String code) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String name = linkAccessTokens.cookieName(code);
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private boolean absentKnown(String code) {
        if (properties.getShortLink().getAbsentTtlSeconds() <= 0) {
            return false;
        }
        try {
            return ShortLinkCrudService.ABSENT_SENTINEL.equals(
                    stringRedisTemplate.opsForValue().get(ShortLinkCrudService.ABSENT_KEY_PREFIX + code));
        } catch (Exception ex) {
            log.warn("absent probe failed for {}: {}", code, ex.getMessage());
            return false;
        }
    }

    private void markAbsent(String code) {
        if (properties.getShortLink().getAbsentTtlSeconds() <= 0) {
            return;
        }
        long ttl = ShortLinkCrudService.jitteredTtlSeconds(properties.getShortLink().getAbsentTtlSeconds(),
                properties.getShortLink().getAbsentTtlJitterSeconds());
        try {
            stringRedisTemplate.opsForValue().set(
                    ShortLinkCrudService.ABSENT_KEY_PREFIX + code,
                    ShortLinkCrudService.ABSENT_SENTINEL, ttl, TimeUnit.SECONDS);
            meterRegistry.counter("linkforge.cache.absent.put").increment();
        } catch (Exception ex) {
            log.warn("absent write failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "absent_mark").increment();
        }
    }

    private void cacheUrl(String code, String url) {
        long ttl = ShortLinkCrudService.jitteredTtlSeconds(properties.getShortLink().getCacheTtlSeconds(),
                properties.getShortLink().getCacheTtlJitterSeconds());
        urlLocalCache.put(code, url);
        try {
            stringRedisTemplate.opsForValue().set(
                    ShortLinkCrudService.CACHE_KEY_PREFIX + code, url, ttl, TimeUnit.SECONDS);
        } catch (Exception ex) {
            log.warn("l2 write failed for {}: {}", code, ex.getMessage());
            meterRegistry.counter("linkforge.cache.failopen", "op", "l2_set").increment();
        }
    }
}
