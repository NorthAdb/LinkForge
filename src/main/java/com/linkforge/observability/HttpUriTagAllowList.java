package com.linkforge.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;

/**
 * B1 (D-Bw345-45): the http.server.requests `uri` tag may only ever carry the
 * controller templates. Requests that fail before MVC dispatch (container-level
 * rejections, aborted connections) would otherwise record their raw path — including
 * real short codes like /r/{code} values — so anything outside the allow-list
 * collapses to UNKNOWN. New endpoints must be added here or their metrics silently
 * merge into UNKNOWN, which is the safe direction.
 */
@Configuration
public class HttpUriTagAllowList {

    static final Set<String> ALLOWED = Set.of(
            // Redirect hot path (always parameterized — raw short codes collapse to UNKNOWN)
            "/r/{code}", "/r/{code}/unlock",
            // Short links CRUD, bulk import/export, versions, preview, QR
            "/api/links", "/api/links/export", "/api/links/import",
            "/api/links/{code}", "/api/links/{code}/preview",
            "/api/links/{code}/versions", "/api/links/{code}/versions/{version}",
            "/api/links/{code}/versions/{version}/rollback",
            "/api/links/{code}/disable", "/api/links/{code}/enable",
            "/api/links/{code}/qr.png", "/api/links/{code}/qr-share",
            // Click stats, breakdown, A/B report, click logs & export
            "/api/links/{code}/stats", "/api/links/{code}/stats/versions",
            "/api/links/{code}/stats/breakdown", "/api/links/{code}/stats/ab-report",
            "/api/links/{code}/clicks", "/api/links/{code}/clicks/export",
            // Auth lifecycle
            "/api/auth/login", "/api/auth/register", "/api/auth/accept-invitation",
            "/api/auth/refresh", "/api/auth/logout", "/api/auth/logout-all",
            "/api/auth/change-password",
            // Tenant & team management
            "/api/tenant/invitations", "/api/tenant/invitations/{id}",
            "/api/tenant/members", "/api/tenant/members/{userId}",
            "/api/tenant/members/{userId}/reset-password",
            // API keys
            "/api/keys", "/api/keys/{id}",
            // Webhooks
            "/api/webhooks/endpoint", "/api/webhooks/endpoint/rotate-secret",
            // Internal admin ops
            "/api/admin/bloom/rebuild",
            // Health & actuator
            "/api/health",
            "/actuator/health", "/actuator/prometheus", "/actuator/metrics", "/actuator/info");

    @Bean
    MeterFilter httpUriTagFilter() {
        return new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                if (!"http.server.requests".equals(id.getName())) {
                    return id;
                }
                String uri = id.getTag("uri");
                if (uri == null || ALLOWED.contains(uri)) {
                    return id;
                }
                return id.withTag(Tag.of("uri", "UNKNOWN"));
            }
        };
    }
}
