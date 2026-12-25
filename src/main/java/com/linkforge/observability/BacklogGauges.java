package com.linkforge.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.function.ToLongFunction;

/**
 * Samples database-wide backlog off the scrape path. On a failed query the
 * entire last successful observation remains visible, including its timestamp.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BacklogGauges {

    // Count both PENDING and leased PROCESSING rows as undelivered backlog so
    // in-flight or crashed-lease rows never produce a false-zero backlog/age dip.
    private static final String SAMPLE_SQL = """
            SELECT outbox_pending, webhook_pending, webhook_failed,
                   GREATEST(0, COALESCE(TIMESTAMPDIFF(SECOND, outbox_oldest, NOW()), 0)) AS outbox_age,
                   GREATEST(0, COALESCE(TIMESTAMPDIFF(SECOND, webhook_oldest, NOW()), 0)) AS webhook_age,
                   UNIX_TIMESTAMP() AS sampled_at
            FROM (
                SELECT (SELECT COUNT(*) FROM lf_outbox WHERE status IN ('PENDING', 'PROCESSING')) AS outbox_pending,
                       (SELECT COUNT(*) FROM lf_webhook_delivery WHERE status IN ('PENDING', 'PROCESSING')) AS webhook_pending,
                       (SELECT COUNT(*) FROM lf_webhook_delivery WHERE status = 'FAILED') AS webhook_failed,
                       (SELECT MIN(created_at) FROM lf_outbox WHERE status IN ('PENDING', 'PROCESSING')) AS outbox_oldest,
                       (SELECT MIN(created_at) FROM lf_webhook_delivery WHERE status IN ('PENDING', 'PROCESSING')) AS webhook_oldest
            ) backlog
            """;

    private final JdbcTemplate jdbc;
    private final MeterRegistry meterRegistry;
    private volatile Sample lastSample = new Sample(0, 0, 0, 0, 0, 0);

    @PostConstruct
    void register() {
        register("linkforge.outbox.pending", Sample::outboxPending, null);
        register("linkforge.webhook.pending", Sample::webhookPending, null);
        register("linkforge.webhook.failed", Sample::webhookFailed, null);
        register("linkforge.outbox.oldest.pending", Sample::outboxOldestSeconds, "seconds");
        register("linkforge.webhook.oldest.pending", Sample::webhookOldestSeconds, "seconds");
        register("linkforge.backlog.sampled.timestamp", Sample::sampledAt, "seconds");
    }

    private void register(String name, ToLongFunction<Sample> value, String unit) {
        var gauge = Gauge.builder(name, this, sampler -> value.applyAsLong(sampler.lastSample));
        if (unit != null) {
            gauge.baseUnit(unit);
        }
        gauge.register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${linkforge.metrics.backlog-sample-interval-ms:15000}",
            initialDelayString = "${linkforge.metrics.backlog-sample-interval-ms:15000}")
    public void sample() {
        try {
            lastSample = jdbc.queryForObject(SAMPLE_SQL, (rs, row) -> new Sample(
                    rs.getLong("outbox_pending"), rs.getLong("webhook_pending"),
                    rs.getLong("webhook_failed"), rs.getLong("outbox_age"),
                    rs.getLong("webhook_age"), rs.getLong("sampled_at")));
        } catch (Exception ex) {
            log.warn("backlog sample failed: {}", ex.getMessage());
        }
    }

    private record Sample(long outboxPending, long webhookPending, long webhookFailed,
                          long outboxOldestSeconds, long webhookOldestSeconds, long sampledAt) { }
}
