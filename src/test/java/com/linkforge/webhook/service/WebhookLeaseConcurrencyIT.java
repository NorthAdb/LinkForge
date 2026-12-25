package com.linkforge.webhook.service;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.webhook.entity.WebhookDelivery;
import com.linkforge.webhook.entity.WebhookEndpoint;
import com.linkforge.webhook.mapper.WebhookDeliveryMapper;
import com.linkforge.webhook.mapper.WebhookEndpointMapper;
import com.linkforge.webhook.support.WebhookSecretCipher;
import com.linkforge.webhook.support.WebhookSigner;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-B #6b integration tests against real MySQL + real HTTP stub:
 * (a) slow endpoint in the same batch does not head-of-line block a fast endpoint,
 * (b) active PROCESSING leases are skipped by a concurrent claimer,
 * (c) expired PROCESSING leases are reclaimed and delivered.
 *
 * Scheduled ticks are set to 1h so tests drive {@link WebhookDeliveryRelay#drain()}
 * and {@link WebhookDeliveryRelay#claimBatch(int, int)} deterministically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.webhook.allow-private-targets=true",
        "linkforge.webhook.relay-enabled=true",
        "linkforge.webhook.relay-fixed-delay-ms=3600000",
        "linkforge.webhook.relay-initial-delay-ms=3600000",
        "linkforge.webhook.relay-batch-size=200",
        "linkforge.webhook.relay-concurrency=4",
        "linkforge.webhook.relay-lease-seconds=60",
        "linkforge.webhook.connect-timeout-ms=2000",
        "linkforge.webhook.request-timeout-ms=10000",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookLeaseConcurrencyIT extends AbstractIntegrationTest {

    private static HttpServer stub;
    private static ExecutorService stubExecutor;
    private static final AtomicInteger PORT = new AtomicInteger();
    private static final List<String> RECEIVED_EVENT_IDS = new CopyOnWriteArrayList<>();
    private static volatile CountDownLatch slowEntered;
    private static volatile CountDownLatch slowRelease;
    private static volatile CountDownLatch fastArrived;

    @Autowired
    private WebhookDeliveryRelay relay;

    @Autowired
    private WebhookEndpointMapper endpointMapper;

    @Autowired
    private WebhookDeliveryMapper deliveryMapper;

    @Autowired
    private WebhookSecretCipher cipher;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeAll
    static void startStub() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubExecutor = Executors.newFixedThreadPool(8);
        stub.setExecutor(stubExecutor);
        PORT.set(stub.getAddress().getPort());
        stub.createContext("/fast", WebhookLeaseConcurrencyIT::handleFast);
        stub.createContext("/slow", WebhookLeaseConcurrencyIT::handleSlow);
        stub.start();
    }

    private static void handleFast(HttpExchange exchange) throws IOException {
        try {
            exchange.getRequestBody().readAllBytes();
            RECEIVED_EVENT_IDS.add(exchange.getRequestHeaders().getFirst(WebhookSigner.HEADER_EVENT_ID));
            exchange.sendResponseHeaders(200, -1);
            CountDownLatch latch = fastArrived;
            if (latch != null) {
                latch.countDown();
            }
        } finally {
            exchange.close();
        }
    }

    private static void handleSlow(HttpExchange exchange) throws IOException {
        try {
            exchange.getRequestBody().readAllBytes();
            RECEIVED_EVENT_IDS.add(exchange.getRequestHeaders().getFirst(WebhookSigner.HEADER_EVENT_ID));
            CountDownLatch entered = slowEntered;
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch release = slowRelease;
            if (release != null) {
                release.await(15, TimeUnit.SECONDS);
            }
            exchange.sendResponseHeaders(200, -1);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    @AfterAll
    static void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
        if (stubExecutor != null) {
            stubExecutor.shutdownNow();
        }
    }

    private long createEndpoint(long tenantId, String path) {
        WebhookEndpoint ep = new WebhookEndpoint();
        ep.setTenantId(tenantId);
        ep.setUrl("http://127.0.0.1:" + PORT.get() + path);
        ep.setSecret(cipher.encrypt(WebhookSecretCipher.generateSecret()));
        ep.setEnabled(true);
        ep.setDeliveryMode(WebhookEndpoint.MODE_PER_CLICK);
        ep.setAggregateWindowSeconds(60);
        ep.setAggregateMaxEvents(100);
        ep.setCreatedAt(LocalDateTime.now());
        ep.setUpdatedAt(LocalDateTime.now());
        endpointMapper.insert(ep);
        return ep.getId();
    }

    private long insertDelivery(long tenantId, long endpointId, String eventId, String status) {
        WebhookDelivery d = new WebhookDelivery();
        d.setTenantId(tenantId);
        d.setEndpointId(endpointId);
        d.setEventId(eventId);
        d.setEventType("link.clicked");
        d.setPayload("{\"id\":\"" + eventId + "\"}");
        d.setStatus(status);
        d.setAttempts(0);
        d.setCreatedAt(LocalDateTime.now());
        deliveryMapper.insert(d);
        return d.getId();
    }

    private static long uniqueTenantId() {
        return Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000L + 100_000L;
    }

    @Test
    void activeLeaseIsSkippedByConcurrentClaimer() {
        long tenantId = uniqueTenantId();
        long endpointId = createEndpoint(tenantId, "/fast");
        String eventId = "evt_lease_skip_" + UUID.randomUUID();
        long deliveryId = insertDelivery(tenantId, endpointId, eventId, WebhookDelivery.STATUS_PENDING);

        try {
            List<WebhookDelivery> firstClaim = relay.claimBatch(100, 60);
            assertTrue(firstClaim.stream().anyMatch(d -> d.getId().equals(deliveryId)),
                    "first claimer must claim the PENDING row");

            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status, TIMESTAMPDIFF(SECOND, NOW(), locked_until) AS lease_remaining "
                            + "FROM lf_webhook_delivery WHERE id = ?", deliveryId);
            assertEquals("PROCESSING", row.get("status"));
            long remaining = ((Number) row.get("lease_remaining")).longValue();
            assertTrue(remaining > 0 && remaining <= 65,
                    "locked_until must be set on the DB clock: " + row);

            List<WebhookDelivery> secondClaim = relay.claimBatch(100, 60);
            assertFalse(secondClaim.stream().anyMatch(d -> d.getId().equals(deliveryId)),
                    "second claimer must skip PROCESSING row with active lease");
        } finally {
            jdbc.update("UPDATE lf_webhook_delivery SET status = 'FAILED', locked_until = NULL WHERE id = ?",
                    deliveryId);
        }
    }

    @Test
    void expiredLeaseIsReclaimedAndDelivered() {
        long tenantId = uniqueTenantId();
        long endpointId = createEndpoint(tenantId, "/fast");
        String eventId = "evt_lease_reclaim_" + UUID.randomUUID();
        long deliveryId = insertDelivery(tenantId, endpointId, eventId, WebhookDelivery.STATUS_PROCESSING);
        jdbc.update("UPDATE lf_webhook_delivery SET locked_until = DATE_SUB(NOW(), INTERVAL 10 SECOND) WHERE id = ?",
                deliveryId);

        relay.drain();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, attempts, locked_until FROM lf_webhook_delivery WHERE id = ?", deliveryId);
        assertEquals("SENT", row.get("status"), "expired lease must be reclaimed and delivered: " + row);
        assertEquals(1, ((Number) row.get("attempts")).intValue());
        assertNull(row.get("locked_until"), "locked_until must clear on completion");
        assertTrue(RECEIVED_EVENT_IDS.contains(eventId), "stub must have received reclaimed event");
    }

    @Test
    void slowEndpointDoesNotBlockFastEndpointInSameBatch() throws Exception {
        long slowTenant = uniqueTenantId();
        long fastTenant = uniqueTenantId();
        long slowEp = createEndpoint(slowTenant, "/slow");
        long fastEp = createEndpoint(fastTenant, "/fast");
        String slowEvent = "evt_slow_" + UUID.randomUUID();
        String fastEvent = "evt_fast_" + UUID.randomUUID();
        long slowId = insertDelivery(slowTenant, slowEp, slowEvent, WebhookDelivery.STATUS_PENDING);
        long fastId = insertDelivery(fastTenant, fastEp, fastEvent, WebhookDelivery.STATUS_PENDING);

        slowEntered = new CountDownLatch(1);
        slowRelease = new CountDownLatch(1);
        fastArrived = new CountDownLatch(1);
        try {
            Thread drainThread = new Thread(() -> relay.drain());
            drainThread.start();

            assertTrue(slowEntered.await(10, TimeUnit.SECONDS), "slow request must reach stub");
            assertTrue(fastArrived.await(10, TimeUnit.SECONDS),
                    "fast endpoint must be delivered concurrently while slow endpoint is still hanging");

            // Fast row must converge to SENT before slow is released
            long deadline = System.currentTimeMillis() + 5_000;
            String fastStatus = null;
            while (System.currentTimeMillis() < deadline) {
                fastStatus = jdbc.queryForObject(
                        "SELECT status FROM lf_webhook_delivery WHERE id = ?", String.class, fastId);
                if ("SENT".equals(fastStatus)) {
                    break;
                }
                Thread.sleep(25);
            }
            assertEquals("SENT", fastStatus,
                    "fast endpoint row must be SENT while slow endpoint is still blocked");
            assertTrue(drainThread.isAlive(), "drain() must wait for slow endpoint to finish");

            slowRelease.countDown();
            drainThread.join(10_000);
            assertFalse(drainThread.isAlive(), "drain() must finish once slow endpoint responds");

            assertEquals("SENT", jdbc.queryForObject(
                    "SELECT status FROM lf_webhook_delivery WHERE id = ?", String.class, slowId));
        } finally {
            slowRelease.countDown();
            slowEntered = null;
            slowRelease = null;
            fastArrived = null;
        }
    }
}
