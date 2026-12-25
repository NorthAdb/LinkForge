package com.linkforge.link.service;

import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.support.ClickFilter;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.link.support.LinkAccessTokens;
import com.linkforge.link.support.PhishingPolicy;
import com.linkforge.link.support.RoutingSnapshotCache;
import com.linkforge.link.support.ShortLinkRowLoader;
import com.linkforge.link.support.SingleFlight;
import com.linkforge.link.support.UrlLocalCache;
import com.linkforge.stats.service.ClickRecordService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P3-4: verifies {@link RedirectResolutionService#unlock} trims leading/trailing
 * whitespace before BCrypt verification, matching {@code encodeAccessPassword()} on write.
 */
class RedirectResolutionServiceUnlockTest {

    private static final String CODE = "pw12345";

    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final RedisRateLimiter rateLimiter = mock(RedisRateLimiter.class);
    private final CodeBloomFilter codeBloom = mock(CodeBloomFilter.class);
    private final ShortLinkRowLoader rowLoader = mock(ShortLinkRowLoader.class);
    private final LinkAccessTokens linkAccessTokens = mock(LinkAccessTokens.class);
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final HttpServletRequest request = mock(HttpServletRequest.class);

    private final RedirectResolutionService service = new RedirectResolutionService(
            mock(StringRedisTemplate.class),
            properties,
            mock(ClickRecordService.class),
            rateLimiter,
            meters,
            codeBloom,
            new SingleFlight<>(properties, meters),
            rowLoader,
            mock(UrlLocalCache.class),
            new RoutingSnapshotCache(properties, meters),
            new ClickFilter(properties),
            mock(PhishingPolicy.class),
            linkAccessTokens,
            passwordEncoder,
            mock(LinkVersionHistory.class));

    private ShortLink protectedLink;

    @BeforeEach
    void setUp() {
        properties.getShortLink().setAbsentTtlSeconds(0);
        protectedLink = new ShortLink();
        protectedLink.setId(42L);
        protectedLink.setCode(CODE);
        protectedLink.setOriginalUrl("https://example.com/secret");
        protectedLink.setStatus(1);
        protectedLink.setLinkVersion(1L);
        protectedLink.setAccessPasswordHash(passwordEncoder.encode("secret123"));

        when(codeBloom.mightContain(CODE)).thenReturn(true);
        when(rowLoader.load(CODE)).thenReturn(protectedLink);
        when(request.getRemoteAddr()).thenReturn("203.0.113.10");
        when(rateLimiter.acquire(anyString(), anyInt(), anyInt()))
                .thenReturn(new RateLimitDecision(true, 0, 1));
        when(linkAccessTokens.issue(42L, CODE, protectedLink.getAccessPasswordHash()))
                .thenReturn("signed-access-token");
    }

    @Test
    void paddedPasswordUnlocksCleanly() {
        ShortLinkService.UnlockResult result = service.unlock(CODE, "  secret123  ", request);

        assertTrue(result.unlocked(), "leading/trailing whitespace must be trimmed before BCrypt match");
        assertNotNull(result.cookieValue());
        assertEquals("signed-access-token", result.cookieValue());
        assertEquals(1.0, meters.get("linkforge.link.unlock").tag("result", "ok").counter().count());
    }

    @Test
    void blankNullAndWrongPasswordsAreRejected() {
        assertFalse(service.unlock(CODE, null, request).unlocked());
        assertNull(service.unlock(CODE, "   ", request).cookieValue());
        assertNull(service.unlock(CODE, "wrong-password", request).cookieValue());
        assertEquals(3.0, meters.get("linkforge.link.unlock").tag("result", "bad_password").counter().count());
    }
}
