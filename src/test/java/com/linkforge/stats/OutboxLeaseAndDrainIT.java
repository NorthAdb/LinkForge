package com.linkforge.stats;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.AbstractIntegrationTest;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.Outbox;
import com.linkforge.stats.mapper.OutboxMapper;
import com.linkforge.stats.mq.ClickEvent;
import com.linkforge.stats.mq.ClickEventPublisher;
import com.linkforge.stats.service.ClickOutboxRelay;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-A #1 & P2-B #6a real-MySQL acceptance tests for {@link ClickOutboxRelay}:
 * (a) >100 rows drain across multiple batches in a single {@code relay()} tick,
 * (b) {@code PROCESSING} rows with unexpired {@code locked_until} (and rows locked
 * by another transaction via {@code FOR UPDATE SKIP LOCKED}) are skipped by a second
 * concurrent claimer, and
 * (c) expired {@code locked_until} rows are automatically reclaimed and marked {@code SENT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class OutboxLeaseAndDrainIT extends AbstractIntegrationTest {

    @Autowired
    private OutboxMapper outboxMapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<String> eventPrefixesToClean = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String prefix : eventPrefixesToClean) {
            jdbc.update("DELETE FROM lf_outbox WHERE event_id LIKE ?", prefix + "%");
        }
        eventPrefixesToClean.clear();
    }

    private ClickOutboxRelay newLocalRelay(int batchSize, int maxBatches, int leaseSeconds,
                                           List<String> publishedEvents) {
        LinkForgeProperties props = new LinkForgeProperties();
        props.getMq().setAsyncClickEnabled(true);
        props.getMq().setRelayEnabled(true);
        props.getMq().setRelayBatchSize(batchSize);
        props.getMq().setRelayMaxBatchesPerTick(maxBatches);
        props.getMq().setRelayLeaseSeconds(leaseSeconds);
        ClickEventPublisher publisher = event -> publishedEvents.add(event.getEventId());
        return new ClickOutboxRelay(outboxMapper, publisher, objectMapper, props,
                new SimpleMeterRegistry(), transactionManager);
    }

    private String eventJson(String eventId) throws Exception {
        ClickEvent event = new ClickEvent(eventId, 1L, 1L, "it-lease",
                null, "127.0.0.1", "JUnit", null, LocalDateTime.now(), null, 1L);
        return objectMapper.writeValueAsString(event);
    }

    @Test
    void drainsMoreThanOneHundredRowsInASingleRelayTick() throws Exception {
        String prefix = "p2-drain-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        eventPrefixesToClean.add(prefix);

        int totalRows = 125;
        List<Object[]> batchArgs = new ArrayList<>(totalRows);
        for (int i = 0; i < totalRows; i++) {
            String eventId = prefix + i;
            batchArgs.add(new Object[]{eventId, eventJson(eventId)});
        }
        // Seed deferred first so no sibling context drains them mid-insert, then release atomically.
        jdbc.batchUpdate(
                "INSERT INTO lf_outbox (event_id, payload, status, attempts, next_attempt_at) "
                        + "VALUES (?, ?, 'PENDING', 0, DATE_ADD(NOW(), INTERVAL 1 DAY))",
                batchArgs);
        jdbc.update("UPDATE lf_outbox SET next_attempt_at = DATE_SUB(NOW(), INTERVAL 1 SECOND) WHERE event_id LIKE ?",
                prefix + "%");

        List<String> published = Collections.synchronizedList(new ArrayList<>());
        ClickOutboxRelay relay = newLocalRelay(50, 10, 60, published);

        relay.relay();

        Long sentCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM lf_outbox WHERE event_id LIKE ? AND status = 'SENT' AND locked_until IS NULL",
                Long.class, prefix + "%");
        assertEquals(totalRows, sentCount,
                "all 125 rows must drain across 3 batches in a single relay() tick");
    }

    @Test
    void unexpiredProcessingLeaseAndConcurrentLockedRowsAreSkipped() throws Exception {
        String prefix = "p2-skip-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        eventPrefixesToClean.add(prefix);

        String leasedEvent = prefix + "leased";
        jdbc.update(
                "INSERT INTO lf_outbox (event_id, payload, status, attempts, next_attempt_at, locked_until) "
                        + "VALUES (?, ?, 'PROCESSING', 0, NULL, DATE_ADD(NOW(), INTERVAL 300 SECOND))",
                leasedEvent, eventJson(leasedEvent));
        Long leasedId = jdbc.queryForObject("SELECT id FROM lf_outbox WHERE event_id = ?", Long.class, leasedEvent);

        ClickOutboxRelay relay = newLocalRelay(100, 1, 60, Collections.synchronizedList(new ArrayList<>()));
        List<Outbox> claimed = relay.claimBatch(100, 60);
        assertFalse(claimed.stream().anyMatch(r -> leasedId.equals(r.getId())),
                "unexpired PROCESSING row must be skipped by another claimer");

        // Now verify real two-connection FOR UPDATE SKIP LOCKED skips rows locked by another open claim TX.
        String lockedA = prefix + "lockA";
        String lockedB = prefix + "lockB";
        jdbc.update(
                "INSERT INTO lf_outbox (event_id, payload, status, attempts, next_attempt_at) "
                        + "VALUES (?, ?, 'PENDING', 0, DATE_SUB(NOW(), INTERVAL 1 SECOND)), "
                        + "(?, ?, 'PENDING', 0, DATE_SUB(NOW(), INTERVAL 1 SECOND))",
                lockedA, eventJson(lockedA), lockedB, eventJson(lockedB));

        CountDownLatch tx1Locked = new CountDownLatch(1);
        CountDownLatch releaseTx1 = new CountDownLatch(1);
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<Set<Long>> f1 = exec.submit(() -> txTemplate.execute(status -> {
                List<Outbox> first = outboxMapper.selectClaimableBatch(1);
                Set<Long> ids = new HashSet<>();
                for (Outbox r : first) {
                    ids.add(r.getId());
                }
                if (!ids.isEmpty()) {
                    outboxMapper.markProcessing(new ArrayList<>(ids), 60);
                }
                tx1Locked.countDown();
                try {
                    releaseTx1.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ids;
            }));

            assertTrue(tx1Locked.await(10, TimeUnit.SECONDS), "tx1 must acquire lock");

            // While tx1 still holds the FOR UPDATE lock on its claimed row, tx2 must NOT block and must get disjoint rows.
            Future<Set<Long>> f2 = exec.submit(() -> {
                List<Outbox> second = relay.claimBatch(10, 60);
                Set<Long> ids = new HashSet<>();
                for (Outbox r : second) {
                    ids.add(r.getId());
                }
                return ids;
            });

            Set<Long> tx2Ids = f2.get(5, TimeUnit.SECONDS);
            releaseTx1.countDown();
            Set<Long> tx1Ids = f1.get(5, TimeUnit.SECONDS);

            assertTrue(Collections.disjoint(tx1Ids, tx2Ids),
                    "FOR UPDATE SKIP LOCKED claimers must never claim overlapping rows: tx1=" + tx1Ids + " tx2=" + tx2Ids);
        } finally {
            releaseTx1.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    void expiredProcessingLeaseIsReclaimedAndSent() throws Exception {
        String prefix = "p2-reclaim-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        eventPrefixesToClean.add(prefix);

        String eventId = prefix + "expired";
        jdbc.update(
                "INSERT INTO lf_outbox (event_id, payload, status, attempts, next_attempt_at, locked_until) "
                        + "VALUES (?, ?, 'PROCESSING', 1, NULL, DATE_SUB(NOW(), INTERVAL 10 SECOND))",
                eventId, eventJson(eventId));
        Long rowId = jdbc.queryForObject("SELECT id FROM lf_outbox WHERE event_id = ?", Long.class, eventId);

        List<String> published = Collections.synchronizedList(new ArrayList<>());
        ClickOutboxRelay relay = newLocalRelay(100, 5, 60, published);
        relay.relay();

        Outbox after = outboxMapper.selectById(rowId);
        assertEquals(Outbox.STATUS_SENT, after.getStatus(), "expired PROCESSING row must be reclaimed and marked SENT");
        assertNotNull(after.getSentAt(), "sent_at must be stamped");
        assertNull(after.getLockedUntil(), "locked_until must be cleared after SENT");
    }
}
