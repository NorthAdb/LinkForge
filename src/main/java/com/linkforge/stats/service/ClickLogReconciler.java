package com.linkforge.stats.service;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.ClickLog;
import com.linkforge.stats.mapper.ClickLogMapper;
import com.linkforge.stats.mq.ClickEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Safety net for sync-written rows not yet consumed (A7: live delivery belongs to
 * ClickOutboxRelay; this loop is skipped entirely while the sync write is off).
 * Replay uses the same deterministic "log-{id}" eventIds as the outbox path, so rows
 * already counted are skipped and each click counts exactly once. Detail rows the
 * consumer backfilled carry their UUID eventId and are excluded by the scan.
 *
 * <p>The scan is bounded by {@code linkforge.mq.reconcile-lookback-hours} (default 168h / 7 days)
 * so multi-month historical tables are never full-scanned.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClickLogReconciler {

    static final int DEFAULT_LOOKBACK_HOURS = 168;
    static final int BATCH_LIMIT = 500;

    private final ClickLogMapper clickLogMapper;
    private final ClickStatsService clickStatsService;
    private final LinkForgeProperties properties;

    @Scheduled(fixedDelayString = "${linkforge.mq.reconcile-fixed-delay-ms:30000}",
            initialDelayString = "${linkforge.mq.reconcile-initial-delay-ms:15000}")
    public void reconcile() {
        if (!properties.getMq().isAsyncClickEnabled() || !properties.getMq().isSyncClickEnabled()) {
            return;
        }
        try {
            int lookbackHours = properties.getMq().getReconcileLookbackHours();
            if (lookbackHours <= 0) {
                lookbackHours = DEFAULT_LOOKBACK_HOURS;
            }
            LocalDateTime cutoff = LocalDateTime.now().minusHours(lookbackHours);
            List<ClickLog> pending = clickLogMapper.selectUnconsumed(cutoff, BATCH_LIMIT);
            for (ClickLog row : pending) {
                try {
                    clickStatsService.consume(new ClickEvent(
                            "log-" + row.getId(), row.getTenantId(), row.getLinkId(), row.getCode(),
                            null, row.getIp(), row.getUserAgent(), row.getReferer(), row.getClickedAt(),
                            row.getVariant(), row.getLinkVersion()));
                } catch (Exception ex) {
                    log.warn("reconcile failed for click log {}: {}", row.getId(), ex.getMessage());
                }
            }
            if (!pending.isEmpty()) {
                log.info("reconciled {} click rows into stats", pending.size());
            }
        } catch (Exception ex) {
            log.warn("click reconcile pass failed: {}", ex.getMessage());
        }
    }
}
