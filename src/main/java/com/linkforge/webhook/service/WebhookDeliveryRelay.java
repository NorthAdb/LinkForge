package com.linkforge.webhook.service;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.webhook.entity.WebhookDelivery;
import com.linkforge.webhook.entity.WebhookEndpoint;
import com.linkforge.webhook.mapper.WebhookDeliveryMapper;
import com.linkforge.webhook.mapper.WebhookEndpointMapper;
import com.linkforge.webhook.support.PinnedHttpSender;
import com.linkforge.webhook.support.WebhookSecretCipher;
import com.linkforge.webhook.support.WebhookSigner;
import com.linkforge.webhook.support.WebhookTargetGuard;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * B-wave2 D-Bw2-13/14 + P2-B #6b: drains claimable webhook deliveries over HTTP
 * through {@link PinnedHttpSender} (D-C4-1: it connects only to the addresses
 * {@link WebhookTargetGuard#resolveForSend(String)} validated, so a second DNS
 * resolution can never pick a different endpoint).
 *
 * <p>Lease claiming: each {@link #drain()} tick claims a batch inside a short
 * {@link TransactionTemplate} using {@code SELECT ... FOR UPDATE SKIP LOCKED}
 * and immediately marks claimed rows {@code PROCESSING} with a DB-clock
 * {@code locked_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND)} lease
 * before committing — no DB lock is held across outbound HTTP I/O, concurrent
 * relay instances skip active leases, and crashed workers' expired leases are
 * automatically reclaimed.
 *
 * <p>Bounded concurrency: the claimed batch is dispatched across a bounded
 * {@link ExecutorService} sized from {@code linkforge.webhook.relay-concurrency}
 * (clamped 1..32) so a slow tenant endpoint cannot head-of-line block other
 * tenants in the same batch, while awaiting {@code CompletableFuture.allOf}
 * preserves {@code @Scheduled(fixedDelay)} backpressure.
 */
@Slf4j
@Component
public class WebhookDeliveryRelay {

    static final int MIN_CONCURRENCY = 1;
    static final int MAX_CONCURRENCY = 32;

    private final WebhookDeliveryMapper deliveryMapper;
    private final WebhookEndpointMapper endpointMapper;
    private final WebhookSecretCipher cipher;
    private final WebhookTargetGuard targetGuard;
    private final PinnedHttpSender sender;
    private final LinkForgeProperties properties;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate claimTx;
    private final ExecutorService deliveryExecutor;

    public WebhookDeliveryRelay(WebhookDeliveryMapper deliveryMapper,
                                WebhookEndpointMapper endpointMapper,
                                WebhookSecretCipher cipher,
                                WebhookTargetGuard targetGuard,
                                PinnedHttpSender sender,
                                LinkForgeProperties properties,
                                MeterRegistry meterRegistry,
                                PlatformTransactionManager transactionManager) {
        this.deliveryMapper = deliveryMapper;
        this.endpointMapper = endpointMapper;
        this.cipher = cipher;
        this.targetGuard = targetGuard;
        this.sender = sender;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.claimTx = new TransactionTemplate(transactionManager);
        int concurrency = Math.max(MIN_CONCURRENCY,
                Math.min(MAX_CONCURRENCY, properties.getWebhook().getRelayConcurrency()));
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.deliveryExecutor = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "webhook-relay-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        deliveryExecutor.shutdown();
        try {
            if (!deliveryExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                deliveryExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            deliveryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Scheduled(fixedDelayString = "${linkforge.webhook.relay-fixed-delay-ms:2000}",
            initialDelayString = "${linkforge.webhook.relay-initial-delay-ms:5000}")
    public void drain() {
        LinkForgeProperties.Webhook cfg = properties.getWebhook();
        if (!cfg.isEnabled() || !cfg.isRelayEnabled() || deliveryExecutor.isShutdown()) {
            return;
        }
        // S1-c: without a usable master key no delivery can be signed — skip the
        // WHOLE batch without touching rows (no attempts consumed, no state change).
        // Rows stay PENDING and flow as soon as the key is configured.
        if (!cipher.isAvailable()) {
            meterRegistry.counter("linkforge.webhook.relay.skipped", "reason", "master_key_unavailable").increment();
            return;
        }
        List<WebhookDelivery> batch = claimBatch(cfg.getRelayBatchSize(), cfg.getRelayLeaseSeconds());
        if (batch == null || batch.isEmpty()) {
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(batch.size());
        for (WebhookDelivery delivery : batch) {
            try {
                futures.add(CompletableFuture.runAsync(() -> deliverSafely(delivery), deliveryExecutor));
            } catch (RejectedExecutionException ex) {
                log.debug("webhook relay shutting down; leaving claimed delivery {} for lease expiry",
                        delivery.getId());
                break;
            }
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }
    }

    /**
     * Claims up to {@code limit} due PENDING rows or lease-expired PROCESSING rows
     * in a single short transaction, immediately transitioning them to PROCESSING
     * with a DB-clock {@code locked_until} lease.
     */
    List<WebhookDelivery> claimBatch(int limit, int leaseSeconds) {
        int safeLease = Math.max(1, leaseSeconds);
        return claimTx.execute(status -> {
            List<WebhookDelivery> claimed = deliveryMapper.selectClaimableForUpdate(limit);
            if (!claimed.isEmpty()) {
                List<Long> ids = claimed.stream().map(WebhookDelivery::getId).toList();
                deliveryMapper.markProcessing(ids, safeLease);
            }
            return claimed;
        });
    }

    private void deliverSafely(WebhookDelivery delivery) {
        try {
            deliver(delivery);
        } catch (Exception ex) {
            // N7: a poisoned row must not be re-picked every tick — count the
            // attempt and back it off (or fail it) like any other error.
            log.warn("webhook delivery {} failed unexpectedly: {}", delivery.getId(), ex.getMessage());
            scheduleRetry(delivery, null, "relay exception: " + ex.getClass().getSimpleName());
        }
    }

    private void deliver(WebhookDelivery delivery) {
        WebhookEndpoint endpoint = endpointMapper.selectById(delivery.getEndpointId());
        if (endpoint == null || !Boolean.TRUE.equals(endpoint.getEnabled())) {
            deliveryMapper.markFailed(delivery.getId(), null, "endpoint disabled");
            meterRegistry.counter("linkforge.webhook.delivery", "result", "failed").increment();
            return;
        }
        // resolve+validate ONCE here; the sender below connects only to these addresses,
        // so DNS cannot be flipped between this check and the connection (D-C4-1 rebinding)
        WebhookTargetGuard.ResolvedAddresses resolved = targetGuard.resolveForSend(endpoint.getUrl());
        if (resolved.violationReason() != null) {
            deliveryMapper.markFailed(delivery.getId(), null, "blocked target");
            meterRegistry.counter("linkforge.webhook.blocked").increment();
            meterRegistry.counter("linkforge.webhook.delivery", "result", "failed").increment();
            // D-C4-8: never log the resolved addresses or the guard's inner reason
            log.warn("webhook delivery {} to endpoint {} blocked (event {})",
                    delivery.getId(), endpoint.getId(), delivery.getEventId());
            return;
        }

        String secret;
        try {
            secret = cipher.decrypt(endpoint.getSecret());
        } catch (Exception ex) {
            scheduleRetry(delivery, null, "secret decryption failed");
            return;
        }

        String body = delivery.getPayload();
        long timestamp = System.currentTimeMillis() / 1000;
        Map<String, String> headers = Map.of(
                "Content-Type", "application/json",
                WebhookSigner.HEADER_EVENT_ID, delivery.getEventId(),
                WebhookSigner.HEADER_TIMESTAMP, String.valueOf(timestamp),
                WebhookSigner.HEADER_SIGNATURE, WebhookSigner.sign(secret, timestamp, body));

        PinnedHttpSender.Result result = sender.send(endpoint.getUrl(), resolved.pinned(),
                body.getBytes(StandardCharsets.UTF_8), headers,
                Duration.ofMillis(properties.getWebhook().getConnectTimeoutMs()),
                Duration.ofMillis(properties.getWebhook().getRequestTimeoutMs()));
        if (result instanceof PinnedHttpSender.Failed failed) {
            scheduleRetry(delivery, null, failed.cause().getClass().getSimpleName());
            return;
        }
        int statusCode = ((PinnedHttpSender.Responded) result).statusCode();
        if (statusCode >= 200 && statusCode < 300) {
            deliveryMapper.markSent(delivery.getId(), statusCode, LocalDateTime.now());
            meterRegistry.counter("linkforge.webhook.delivery", "result", "success").increment();
            return;
        }
        if (statusCode == 408 || statusCode == 429 || statusCode >= 500) {
            scheduleRetry(delivery, statusCode, "http " + statusCode);
        } else {
            // the receiver explicitly refused (401/403/404/410/...): retrying is pointless
            deliveryMapper.markFailed(delivery.getId(), statusCode, "http " + statusCode);
            meterRegistry.counter("linkforge.webhook.delivery", "result", "failed").increment();
        }
    }

    /**
     * Schedules the next attempt on the DB clock (markRetry writes DATE_ADD(NOW(), ...)
     * so JVM/DB timezone skew can never stretch or kill the backoff) and counts every
     * attempt, including the final one. First retry waits base·2^1.
     */
    private void scheduleRetry(WebhookDelivery delivery, Integer statusCode, String error) {
        int attempts = (delivery.getAttempts() == null ? 0 : delivery.getAttempts()) + 1;
        LinkForgeProperties.Webhook cfg = properties.getWebhook();
        if (attempts >= cfg.getMaxAttempts()) {
            deliveryMapper.markFailed(delivery.getId(), statusCode, error);
            meterRegistry.counter("linkforge.webhook.delivery", "result", "failed").increment();
            log.warn("webhook delivery {} -> FAILED after {} attempts ({})", delivery.getId(), attempts, error);
            return;
        }
        long backoffSeconds = computeBackoffSeconds(
                attempts, cfg.getBackoffBaseSeconds(), cfg.getBackoffMaxSeconds());
        deliveryMapper.markRetry(delivery.getId(), backoffSeconds, statusCode, error);
        meterRegistry.counter("linkforge.webhook.delivery", "result", "retry").increment();
    }

    static long computeBackoffSeconds(int attempts, long baseSeconds, long maxSeconds) {
        long shift = 1L << Math.min(Math.max(attempts, 0), 30);
        long scaled;
        try {
            scaled = Math.multiplyExact(Math.max(baseSeconds, 0L), shift);
        } catch (ArithmeticException overflow) {
            scaled = Long.MAX_VALUE;
        }
        return Math.min(Math.max(maxSeconds, 0L), scaled);
    }
}
