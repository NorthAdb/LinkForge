package com.linkforge.webhook.service;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.webhook.entity.WebhookDelivery;
import com.linkforge.webhook.entity.WebhookEndpoint;
import com.linkforge.webhook.mapper.WebhookDeliveryMapper;
import com.linkforge.webhook.mapper.WebhookEndpointMapper;
import com.linkforge.webhook.support.PinnedHttpSender;
import com.linkforge.webhook.support.WebhookSecretCipher;
import com.linkforge.webhook.support.WebhookTargetGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebhookDeliveryRelayTest {

    private WebhookDeliveryMapper deliveryMapper;
    private WebhookEndpointMapper endpointMapper;
    private WebhookSecretCipher cipher;
    private WebhookTargetGuard targetGuard;
    private PinnedHttpSender sender;
    private LinkForgeProperties properties;
    private WebhookDeliveryRelay relay;

    @BeforeEach
    void setUp() {
        deliveryMapper = mock(WebhookDeliveryMapper.class);
        endpointMapper = mock(WebhookEndpointMapper.class);
        cipher = mock(WebhookSecretCipher.class);
        targetGuard = mock(WebhookTargetGuard.class);
        sender = mock(PinnedHttpSender.class);
        properties = new LinkForgeProperties();
        properties.getWebhook().setRelayConcurrency(4);
        properties.getWebhook().setRelayLeaseSeconds(60);
        when(cipher.isAvailable()).thenReturn(true);
        when(cipher.decrypt(any())).thenReturn("plain-secret");

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        relay = new WebhookDeliveryRelay(deliveryMapper, endpointMapper, cipher,
                targetGuard, sender, properties, new SimpleMeterRegistry(), txManager);
    }

    @AfterEach
    void tearDown() {
        if (relay != null) {
            relay.shutdown();
        }
    }

    @Test
    void slowEndpointDoesNotBlockFastEndpointInSameBatch() throws Exception {
        WebhookDelivery slowDelivery = delivery(1L, 10L, "evt_slow");
        WebhookDelivery fastDelivery = delivery(2L, 20L, "evt_fast");

        WebhookEndpoint slowEndpoint = endpoint(10L, "https://slow.example/hook");
        WebhookEndpoint fastEndpoint = endpoint(20L, "https://fast.example/hook");

        when(deliveryMapper.selectClaimableForUpdate(anyInt())).thenReturn(List.of(slowDelivery, fastDelivery));
        when(endpointMapper.selectById(10L)).thenReturn(slowEndpoint);
        when(endpointMapper.selectById(20L)).thenReturn(fastEndpoint);

        InetAddress[] pinned = new InetAddress[]{InetAddress.getByName("93.184.216.34")};
        when(targetGuard.resolveForSend(any()))
                .thenReturn(new WebhookTargetGuard.ResolvedAddresses(null, pinned));

        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        CountDownLatch fastMarkedSent = new CountDownLatch(1);

        when(sender.send(eq("https://slow.example/hook"), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    slowStarted.countDown();
                    assertTrue(releaseSlow.await(10, TimeUnit.SECONDS), "slow latch released");
                    return new PinnedHttpSender.Responded(200);
                });
        when(sender.send(eq("https://fast.example/hook"), any(), any(), any(), any(), any()))
                .thenReturn(new PinnedHttpSender.Responded(200));
        when(deliveryMapper.markSent(eq(2L), eq(200), any())).thenAnswer(inv -> {
            fastMarkedSent.countDown();
            return 1;
        });

        Thread drainThread = new Thread(() -> relay.drain());
        drainThread.start();

        assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "slow endpoint must start");
        assertTrue(fastMarkedSent.await(5, TimeUnit.SECONDS),
                "fast endpoint must finish and be marked SENT while slow endpoint is still blocked");
        assertTrue(drainThread.isAlive(),
                "drain() must wait for CompletableFuture.allOf before returning");

        releaseSlow.countDown();
        drainThread.join(5_000);
        assertFalse(drainThread.isAlive(), "drain() must return once all batch deliveries finish");

        verify(deliveryMapper).markProcessing(List.of(1L, 2L), 60);
        verify(deliveryMapper).markSent(eq(1L), eq(200), any(LocalDateTime.class));
        verify(deliveryMapper).markSent(eq(2L), eq(200), any(LocalDateTime.class));
    }

    @Test
    void emptyClaimBatchDoesNotCallMarkProcessing() {
        when(deliveryMapper.selectClaimableForUpdate(anyInt())).thenReturn(List.of());
        relay.drain();
        verify(deliveryMapper, never()).markProcessing(anyList(), anyInt());
    }

    @Test
    void backoffComputationGuardsShiftWidthAndOverflow() {
        assertEquals(20L, WebhookDeliveryRelay.computeBackoffSeconds(1, 10, 3600));
        assertEquals(320L, WebhookDeliveryRelay.computeBackoffSeconds(5, 10, 3600));
        assertEquals(3600L, WebhookDeliveryRelay.computeBackoffSeconds(30, 10, 3600));
        // Previously 1L << 64 wrapped around to 1L -> 10s instead of maxSeconds!
        assertEquals(3600L, WebhookDeliveryRelay.computeBackoffSeconds(31, 10, 3600));
        assertEquals(3600L, WebhookDeliveryRelay.computeBackoffSeconds(64, 10, 3600));
        assertEquals(3600L, WebhookDeliveryRelay.computeBackoffSeconds(100, 10, 3600));
        assertEquals(3600L, WebhookDeliveryRelay.computeBackoffSeconds(30, Long.MAX_VALUE / 2, 3600));
    }

    @Test
    void mapperSqlUsesSkipLockedAndDbClock() throws Exception {
        String selectSql = String.join(" ", WebhookDeliveryMapper.class
                .getMethod("selectClaimableForUpdate", int.class)
                .getAnnotation(Select.class).value()).toUpperCase();
        assertTrue(selectSql.contains("FOR UPDATE SKIP LOCKED"), selectSql);
        assertTrue(selectSql.contains("NEXT_ATTEMPT_AT <= NOW()"), selectSql);
        assertTrue(selectSql.contains("STATUS = 'PROCESSING' AND LOCKED_UNTIL <= NOW()"), selectSql);

        String claimSql = String.join(" ", WebhookDeliveryMapper.class
                .getMethod("markProcessing", List.class, int.class)
                .getAnnotation(Update.class).value()).toUpperCase();
        assertTrue(claimSql.contains("STATUS = 'PROCESSING'"), claimSql);
        assertTrue(claimSql.contains("DATE_ADD(NOW(), INTERVAL #{LEASESECONDS} SECOND)"), claimSql);

        String sentSql = String.join(" ", WebhookDeliveryMapper.class
                .getMethod("markSent", long.class, int.class, LocalDateTime.class)
                .getAnnotation(Update.class).value()).toUpperCase();
        assertTrue(sentSql.contains("LOCKED_UNTIL = NULL"), sentSql);
        assertTrue(sentSql.contains("AND STATUS = 'PROCESSING'"), sentSql);

        String retrySql = String.join(" ", WebhookDeliveryMapper.class
                .getMethod("markRetry", long.class, long.class, Integer.class, String.class)
                .getAnnotation(Update.class).value()).toUpperCase();
        assertTrue(retrySql.contains("STATUS = 'PENDING'"), retrySql);
        assertTrue(retrySql.contains("LOCKED_UNTIL = NULL"), retrySql);
        assertTrue(retrySql.contains("DATE_ADD(NOW(), INTERVAL #{BACKOFFSECONDS} SECOND)"), retrySql);
        assertTrue(retrySql.contains("AND STATUS = 'PROCESSING'"), retrySql);

        String failSql = String.join(" ", WebhookDeliveryMapper.class
                .getMethod("markFailed", long.class, Integer.class, String.class)
                .getAnnotation(Update.class).value()).toUpperCase();
        assertTrue(failSql.contains("STATUS = 'FAILED'"), failSql);
        assertTrue(failSql.contains("LOCKED_UNTIL = NULL"), failSql);
        assertTrue(failSql.contains("AND STATUS = 'PROCESSING'"), failSql);
    }

    private static WebhookDelivery delivery(long id, long endpointId, String eventId) {
        WebhookDelivery d = new WebhookDelivery();
        d.setId(id);
        d.setTenantId(1L);
        d.setEndpointId(endpointId);
        d.setEventId(eventId);
        d.setEventType("link.clicked");
        d.setPayload("{\"id\":\"" + eventId + "\"}");
        d.setStatus(WebhookDelivery.STATUS_PENDING);
        d.setAttempts(0);
        return d;
    }

    private static WebhookEndpoint endpoint(long id, String url) {
        WebhookEndpoint e = new WebhookEndpoint();
        e.setId(id);
        e.setTenantId(1L);
        e.setUrl(url);
        e.setSecret("v1:ciphertext");
        e.setEnabled(true);
        return e;
    }
}
