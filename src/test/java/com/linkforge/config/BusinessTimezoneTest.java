package com.linkforge.config;

import com.linkforge.apikey.entity.ApiKey;
import com.linkforge.apikey.service.ApiKeyService;
import com.linkforge.common.ratelimit.RateLimitDecision;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.link.mapper.LinkVariantMapper;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.security.ApiKeyAuthFilter;
import com.linkforge.stats.dto.VersionClickReport;
import com.linkforge.stats.mapper.ClickDailyMapper;
import com.linkforge.stats.mapper.ClickDimDailyMapper;
import com.linkforge.stats.mapper.ClickLogMapper;
import com.linkforge.stats.mapper.ConsumedEventMapper;
import com.linkforge.stats.service.ClickStatsService;
import com.linkforge.user.entity.UserAccount;
import com.linkforge.user.mapper.UserAccountMapper;
import com.linkforge.webhook.service.WebhookService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-5: verifies unified business timezone ({@code linkforge.timezone}) resolves
 * consistently across {@link LinkForgeProperties}, {@link ClickStatsService#versionReport},
 * and {@link ApiKeyAuthFilter}.
 */
class BusinessTimezoneTest {

    @Test
    void resolvedZoneIdDefaultsToAsiaShanghaiAndHonorsOverride() {
        LinkForgeProperties props = new LinkForgeProperties();
        assertEquals(ZoneId.of("Asia/Shanghai"), props.resolvedZoneId());

        props.setTimezone("  ");
        assertEquals(ZoneId.of("Asia/Shanghai"), props.resolvedZoneId());

        props.setTimezone("UTC");
        assertEquals(ZoneId.of("UTC"), props.resolvedZoneId());

        props.setTimezone("America/New_York");
        assertEquals(ZoneId.of("America/New_York"), props.resolvedZoneId());
    }

    @Test
    void versionReportUsesConfiguredBusinessTimezone() {
        LinkForgeProperties props = new LinkForgeProperties();
        props.setTimezone("America/Los_Angeles");

        ClickLogMapper clickLogMapper = mock(ClickLogMapper.class);
        when(clickLogMapper.selectByVersion(eq(7L), eq(null), any(), any())).thenReturn(List.of());

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus status = new SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(status);

        ClickStatsService statsService = new ClickStatsService(
                mock(ConsumedEventMapper.class),
                mock(ClickDailyMapper.class),
                mock(ClickDimDailyMapper.class),
                clickLogMapper,
                mock(LinkVariantMapper.class),
                mock(ShortLinkMapper.class),
                props,
                mock(WebhookService.class),
                txManager);

        VersionClickReport report = statsService.versionReport(7L, null, 7);
        assertEquals("America/Los_Angeles", report.timezone());
    }

    @Test
    void apiKeyDailyQuotaUsesConfiguredBusinessTimezone() throws Exception {
        LinkForgeProperties props = new LinkForgeProperties();
        props.setTimezone("Pacific/Kiritimati");

        ApiKeyService apiKeyService = mock(ApiKeyService.class);
        UserAccountMapper userMapper = mock(UserAccountMapper.class);
        RedisRateLimiter rateLimiter = mock(RedisRateLimiter.class);

        ApiKey key = new ApiKey();
        key.setId(55L);
        key.setUserId(10L);
        key.setTenantId(1L);
        key.setKeyPrefix("lf_test");
        key.setQuotaPerMinute(10);
        key.setQuotaPerDay(100);
        when(apiKeyService.authenticate("lf_secret")).thenReturn(key);

        UserAccount owner = new UserAccount();
        owner.setId(10L);
        owner.setStatus(1);
        owner.setMustChangePassword(0);
        when(userMapper.selectById(10L)).thenReturn(owner);

        when(rateLimiter.acquire(anyString(), eq(10), eq(60)))
                .thenReturn(new RateLimitDecision(true, 0, 1));
        when(rateLimiter.tryAcquireFixedWindow(anyString(), eq(100), eq(86_400)))
                .thenReturn(false);

        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(
                apiKeyService, userMapper, rateLimiter, props,
                new SimpleMeterRegistry(), mock(StringRedisTemplate.class));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/links");
        request.addHeader(ApiKeyAuthFilter.API_KEY_HEADER, "lf_secret");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, mock(FilterChain.class));

        String expectedDay = LocalDate.now(ZoneId.of("Pacific/Kiritimati"))
                .format(DateTimeFormatter.BASIC_ISO_DATE);
        verify(rateLimiter).tryAcquireFixedWindow(
                eq("linkforge:rl:apikey:day:55:" + expectedDay), eq(100), eq(86_400));
        assertEquals(429, response.getStatus());
    }
}
