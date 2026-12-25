package com.linkforge.stats.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.Outbox;
import com.linkforge.stats.mapper.OutboxMapper;
import com.linkforge.stats.mq.ClickEvent;
import com.linkforge.stats.mq.ClickEventPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * A7 + P2 relay: drains PENDING outbox rows (and expired PROCESSING leases) to
 * RabbitMQ. Each batch is claimed inside a short {@code FOR UPDATE SKIP LOCKED}
 * transaction that sets {@code status = 'PROCESSING'} and {@code locked_until}
 * on the DB clock and commits before any RabbitMQ I/O. One scheduled tick drains
 * up to {@code relay-max-batches-per-tick} full batches so catch-up is not
 * capped to one batch per fixed delay. A failed publish returns the row to
 * PENDING with growing backoff; rows exceeding relay-max-attempts become FAILED.
 */
@Slf4j
@Component
public class ClickOutboxRelay {

    private static final long MAX_BACKOFF_SECONDS = 60;

    private final OutboxMapper outboxMapper;
    private final ClickEventPublisher clickEventPublisher;
    private final ObjectMapper objectMapper;
    private final LinkForgeProperties properties;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate claimTx;

    public ClickOutboxRelay(OutboxMapper outboxMapper,
                            ClickEventPublisher clickEventPublisher,
                            ObjectMapper objectMapper,
                            LinkForgeProperties properties,
                            MeterRegistry meterRegistry,
                            PlatformTransactionManager transactionManager) {
        this.outboxMapper = outboxMapper;
        this.clickEventPublisher = clickEventPublisher;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.claimTx = new TransactionTemplate(transactionManager);
    }

    /**
     * Atomically claims up to {@code batchSize} due or lease-expired outbox rows
     * using {@code FOR UPDATE SKIP LOCKED}, marks them {@code PROCESSING} with a
     * DB-clock lease, and commits immediately so no row locks are held during I/O.
     */
    public List<Outbox> claimBatch(int batchSize, int leaseSeconds) {
        int limit = Math.max(1, batchSize);
        int lease = Math.max(1, leaseSeconds);
        List<Outbox> claimed = claimTx.execute(status -> {
            List<Outbox> rows = outboxMapper.selectClaimableBatch(limit);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<Long> ids = rows.stream().map(Outbox::getId).toList();
            outboxMapper.markProcessing(ids, lease);
            return rows;
        });
        return claimed == null ? List.of() : claimed;
    }

    @Scheduled(fixedDelayString = "${linkforge.mq.relay-fixed-delay-ms:2000}",
            initialDelayString = "${linkforge.mq.relay-initial-delay-ms:3000}")
    public void relay() {
        LinkForgeProperties.Mq mq = properties.getMq();
        if (!mq.isRelayEnabled() || !mq.isAsyncClickEnabled()) {
            return;
        }
        int batchSize = Math.max(1, mq.getRelayBatchSize());
        int maxBatches = Math.max(1, mq.getRelayMaxBatchesPerTick());
        int leaseSeconds = Math.max(1, mq.getRelayLeaseSeconds());
        int totalSent = 0;
        try {
            for (int pass = 0; pass < maxBatches; pass++) {
                if (!mq.isRelayEnabled() || !mq.isAsyncClickEnabled()) {
                    break;
                }
                List<Outbox> batch = claimBatch(batchSize, leaseSeconds);
                if (batch.isEmpty()) {
                    break;
                }
                for (Outbox row : batch) {
                    int attempts = row.getAttempts() == null ? 0 : row.getAttempts();
                    if (attempts >= mq.getRelayMaxAttempts()) {
                        if (outboxMapper.markFailed(row.getId()) > 0) {
                            meterRegistry.counter("linkforge.outbox.failed").increment();
                            log.error("outbox event={} exceeded {} attempts, marked FAILED",
                                    row.getEventId(), mq.getRelayMaxAttempts());
                        }
                        continue;
                    }
                    try {
                        ClickEvent event = objectMapper.readValue(row.getPayload(), ClickEvent.class);
                        clickEventPublisher.publish(event);
                        if (outboxMapper.markSent(row.getId()) > 0) {
                            totalSent++;
                            meterRegistry.counter("linkforge.outbox.sent").increment();
                        }
                    } catch (Exception ex) {
                        outboxMapper.markRetry(row.getId(), backoffSeconds(attempts));
                        log.warn("outbox relay deferred event={} attempt={}: {}",
                                row.getEventId(), attempts + 1, ex.getMessage());
                    }
                }
                if (batch.size() < batchSize) {
                    break;
                }
            }
            if (totalSent > 0) {
                log.info("outbox relay delivered {} events", totalSent);
            }
        } catch (Exception ex) {
            log.warn("outbox relay pass failed: {}", ex.getMessage());
        }
    }

    private static long backoffSeconds(Integer attempts) {
        int n = attempts == null ? 0 : attempts;
        return Math.min(MAX_BACKOFF_SECONDS, 1L << Math.min(n, 6));
    }
}
