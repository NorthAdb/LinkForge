package com.linkforge.stats;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.stats.entity.Outbox;
import com.linkforge.stats.mapper.OutboxMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * T-M3 + P2 lease status guards: every outbox mark* update is a CAS on the row
 * currently being leased ({@code PROCESSING}). Unleased PENDING rows and terminal
 * SENT / FAILED rows cannot be flipped by a stale or concurrent relay instance.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class OutboxStatusGuardIT extends AbstractIntegrationTest {

    @Autowired
    private OutboxMapper outboxMapper;

    private final List<Long> insertedIds = new ArrayList<>();

    @AfterEach
    void cleanRows() {
        for (Long id : insertedIds) {
            outboxMapper.deleteById(id);
        }
    }

    private Outbox insertPending() {
        Outbox row = new Outbox();
        row.setEventId("guard-it-" + System.nanoTime());
        row.setPayload("{}");
        row.setStatus(Outbox.STATUS_PENDING);
        row.setAttempts(0);
        // far-future schedule: any sibling context relay must never pick these rows up
        row.setNextAttemptAt(LocalDateTime.now().plusDays(1));
        row.setCreatedAt(LocalDateTime.now());
        outboxMapper.insert(row);
        insertedIds.add(row.getId());
        return row;
    }

    @Test
    void unleasedPendingRowCannotBeMarkedDirectly() {
        Outbox row = insertPending();

        assertEquals(0, outboxMapper.markSent(row.getId()), "unleased PENDING cannot jump to SENT");
        assertEquals(0, outboxMapper.markRetry(row.getId(), 30), "unleased PENDING cannot markRetry");
        assertEquals(0, outboxMapper.markFailed(row.getId()), "unleased PENDING cannot jump to FAILED");
        assertEquals(Outbox.STATUS_PENDING, outboxMapper.selectById(row.getId()).getStatus());
    }

    @Test
    void sentRowCannotBeFlippedByLaterMarks() {
        Outbox row = insertPending();
        assertEquals(1, outboxMapper.markProcessing(List.of(row.getId()), 60));

        assertEquals(1, outboxMapper.markSent(row.getId()), "PROCESSING -> SENT applies");
        assertEquals(0, outboxMapper.markSent(row.getId()), "already SENT: the guard rejects a repeat");
        assertEquals(0, outboxMapper.markFailed(row.getId()), "SENT must not flip to FAILED");
        assertEquals(0, outboxMapper.markRetry(row.getId(), 30), "SENT must not be rescheduled");

        Outbox after = outboxMapper.selectById(row.getId());
        assertEquals(Outbox.STATUS_SENT, after.getStatus());
        assertEquals(0, after.getAttempts(), "the rejected retry must not burn an attempt");
        assertNotNull(after.getSentAt());
        assertNull(after.getLockedUntil(), "SENT clears locked_until");
    }

    @Test
    void processingRowRetriesToPendingAndFailsNormally() {
        Outbox row = insertPending();
        assertEquals(1, outboxMapper.markProcessing(List.of(row.getId()), 60));

        assertEquals(1, outboxMapper.markRetry(row.getId(), 30));
        Outbox retried = outboxMapper.selectById(row.getId());
        assertEquals(Outbox.STATUS_PENDING, retried.getStatus());
        assertEquals(1, retried.getAttempts());
        assertNull(retried.getLockedUntil(), "retry clears locked_until");

        assertEquals(1, outboxMapper.markProcessing(List.of(row.getId()), 60));
        assertEquals(1, outboxMapper.markFailed(row.getId()));
        Outbox failed = outboxMapper.selectById(row.getId());
        assertEquals(Outbox.STATUS_FAILED, failed.getStatus());
        assertNull(failed.getLockedUntil(), "FAILED clears locked_until");
        assertEquals(0, outboxMapper.markSent(row.getId()), "FAILED is terminal for the relay marks");
    }
}
