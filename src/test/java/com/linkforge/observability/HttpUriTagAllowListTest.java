package com.linkforge.observability;

import com.linkforge.apikey.controller.ApiKeyController;
import com.linkforge.link.controller.BloomAdminController;
import com.linkforge.link.controller.HealthController;
import com.linkforge.link.controller.RedirectController;
import com.linkforge.link.controller.ShortLinkController;
import com.linkforge.stats.controller.StatsController;
import com.linkforge.user.controller.AuthController;
import com.linkforge.user.controller.TeamController;
import com.linkforge.webhook.controller.WebhookController;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.config.MeterFilter;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * P3-1: verifies {@link HttpUriTagAllowList} allows every parameterized Spring MVC
 * route in the codebase (plus exposed actuator endpoints) while collapsing raw or
 * unknown paths (such as real short codes) to {@code UNKNOWN}.
 */
class HttpUriTagAllowListTest {

    private static final List<Class<?>> CONTROLLERS = List.of(
            ApiKeyController.class,
            BloomAdminController.class,
            HealthController.class,
            RedirectController.class,
            ShortLinkController.class,
            StatsController.class,
            AuthController.class,
            TeamController.class,
            WebhookController.class);

    private final MeterFilter filter = new HttpUriTagAllowList().httpUriTagFilter();

    private Meter.Id mapHttpUri(String uri) {
        Meter.Id id = new Meter.Id("http.server.requests",
                Tags.of("uri", uri, "method", "GET"), null, null, Meter.Type.TIMER);
        return filter.map(id);
    }

    @Test
    void everyControllerEndpointTemplateIsAllowed() {
        List<String> discovered = new ArrayList<>();
        for (Class<?> controller : CONTROLLERS) {
            RequestMapping typeMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String[] prefixes = (typeMapping != null && typeMapping.path().length > 0)
                    ? typeMapping.path() : new String[]{""};
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                String[] paths = mapping.path().length > 0 ? mapping.path() : new String[]{""};
                for (String prefix : prefixes) {
                    for (String path : paths) {
                        String full = normalizePath(prefix, path);
                        discovered.add(full);
                        assertEquals(full, mapHttpUri(full).getTag("uri"),
                                "controller route must be allow-listed: " + full);
                    }
                }
            }
        }
        assertFalse(discovered.isEmpty(), "must discover controller routes");
    }

    @Test
    void keyEndpointsAndActuatorPassAllowList() {
        List<String> expected = List.of(
                "/r/{code}", "/r/{code}/unlock",
                "/api/links", "/api/links/export", "/api/links/import",
                "/api/links/{code}", "/api/links/{code}/preview",
                "/api/links/{code}/versions", "/api/links/{code}/versions/{version}",
                "/api/links/{code}/versions/{version}/rollback",
                "/api/links/{code}/disable", "/api/links/{code}/enable",
                "/api/links/{code}/qr.png", "/api/links/{code}/qr-share",
                "/api/links/{code}/stats", "/api/links/{code}/stats/versions",
                "/api/links/{code}/stats/breakdown", "/api/links/{code}/stats/ab-report",
                "/api/links/{code}/clicks", "/api/links/{code}/clicks/export",
                "/api/auth/login", "/api/auth/register", "/api/auth/accept-invitation",
                "/api/auth/refresh", "/api/auth/logout", "/api/auth/logout-all",
                "/api/auth/change-password",
                "/api/tenant/invitations", "/api/tenant/invitations/{id}",
                "/api/tenant/members", "/api/tenant/members/{userId}",
                "/api/tenant/members/{userId}/reset-password",
                "/api/keys", "/api/keys/{id}",
                "/api/webhooks/endpoint", "/api/webhooks/endpoint/rotate-secret",
                "/api/admin/bloom/rebuild",
                "/api/health",
                "/actuator/health", "/actuator/prometheus", "/actuator/metrics", "/actuator/info");

        for (String uri : expected) {
            assertEquals(uri, mapHttpUri(uri).getTag("uri"), "expected allow-listed: " + uri);
        }
    }

    @Test
    void unknownAndRawHighCardinalityPathsCollapseToUnknown() {
        List<String> rejected = List.of(
                "/r/AbCd123",
                "/r/AbCd123/unlock",
                "/api/links/AbCd123",
                "/api/links/AbCd123/stats",
                "/api/keys/999",
                "/api/tenant/members/42",
                "/api/unknown",
                "/favicon.ico",
                "/wp-login.php");

        for (String raw : rejected) {
            assertEquals("UNKNOWN", mapHttpUri(raw).getTag("uri"),
                    "raw or unknown path must collapse to UNKNOWN: " + raw);
        }
    }

    @Test
    void nonHttpMetersAndMissingUriTagPassThroughUntouched() {
        Meter.Id custom = new Meter.Id("linkforge.custom", Tags.of("uri", "/raw/path"),
                null, null, Meter.Type.COUNTER);
        assertEquals("/raw/path", filter.map(custom).getTag("uri"));

        Meter.Id noUri = new Meter.Id("http.server.requests", Tags.of("method", "GET"),
                null, null, Meter.Type.TIMER);
        assertNull(filter.map(noUri).getTag("uri"));
    }

    private static String normalizePath(String prefix, String path) {
        String combined = (prefix == null ? "" : prefix) + (path == null ? "" : path);
        return combined.replaceAll("/+", "/");
    }
}
