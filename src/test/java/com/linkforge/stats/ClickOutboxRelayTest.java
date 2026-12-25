package com.linkforge.stats;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.Outbox;
import com.linkforge.stats.mapper.OutboxMapper;
import com.linkforge.stats.mq.ClickEventPublisher;
import com.linkforge.stats.service.ClickOutboxRelay;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClickOutboxRelayTest {

    private final OutboxMapper mapper = mock(OutboxMapper.class);
    private final ClickEventPublisher publisher = mock(ClickEventPublisher.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final PlatformTransactionManager txManager = new NoOpTransactionManager();
    private final ClickOutboxRelay relay = new ClickOutboxRelay(
            mapper, publisher, new ObjectMapper(), properties, meters, txManager);

    ClickOutboxRelayTest() {
        properties.getMq().setAsyncClickEnabled(true);
        properties.getMq().setRelayBatchSize(100);
        properties.getMq().setRelayMaxBatchesPerTick(20);
        properties.getMq().setRelayLeaseSeconds(60);
        when(mapper.selectClaimableBatch(anyInt())).thenReturn(List.of(row(1L, "stable-event", 0)));
    }

    private static Outbox row(long id, String eventId, int attempts) {
        Outbox row = new Outbox();
        row.setId(id);
        row.setEventId(eventId);
        row.setAttempts(attempts);
        row.setPayload("{\"eventId\":\"" + eventId + "\"}");
        return row;
    }

    private static List<Outbox> batch(long startId, int count) {
        List<Outbox> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = startId + i;
            rows.add(row(id, "evt-" + id, 0));
        }
        return rows;
    }

    @Test
    void countsOnlyTheRelayWhichChangesTheRowAndClaimsBeforePublish() {
        when(mapper.markSent(1L)).thenReturn(1, 0);
        relay.relay();
        relay.relay();

        assertEquals(1, meters.get("linkforge.outbox.sent").counter().count());
        InOrder order = inOrder(mapper, publisher);
        order.verify(mapper).selectClaimableBatch(100);
        order.verify(mapper).markProcessing(List.of(1L), 60);
        order.verify(publisher).publish(any());
        order.verify(mapper).markSent(1L);
    }

    @Test
    void failedPublishSchedulesRetryWithoutMarkingSent() {
        doThrow(new IllegalStateException("publisher confirm failed")).when(publisher).publish(any());
        relay.relay();
        verify(mapper).markProcessing(List.of(1L), 60);
        verify(mapper).markRetry(1L, 1L);
        verify(mapper, never()).markSent(1L);
    }

    @Test
    void exhaustedAttemptsMarksFailedWithoutPublishing() {
        properties.getMq().setRelayMaxAttempts(5);
        when(mapper.selectClaimableBatch(anyInt())).thenReturn(List.of(row(7L, "exhausted", 5)));
        when(mapper.markFailed(7L)).thenReturn(1);

        relay.relay();

        verify(mapper).markProcessing(List.of(7L), 60);
        verify(mapper).markFailed(7L);
        verify(publisher, never()).publish(any());
        assertEquals(1, meters.get("linkforge.outbox.failed").counter().count());
    }

    @Test
    void boundedDrainLoopDrainsMoreThanOneBatchInSingleTick() {
        properties.getMq().setRelayBatchSize(100);
        properties.getMq().setRelayMaxBatchesPerTick(20);
        when(mapper.selectClaimableBatch(100))
                .thenReturn(batch(1, 100), batch(101, 100), batch(201, 35));
        when(mapper.markSent(anyLong())).thenReturn(1);

        relay.relay();

        verify(mapper, times(3)).selectClaimableBatch(100);
        verify(mapper, times(3)).markProcessing(anyList(), eq(60));
        verify(publisher, times(235)).publish(any());
        assertEquals(235, meters.get("linkforge.outbox.sent").counter().count());
    }

    @Test
    void boundedDrainLoopStopsAtRelayMaxBatchesPerTick() {
        properties.getMq().setRelayBatchSize(2);
        properties.getMq().setRelayMaxBatchesPerTick(3);
        when(mapper.selectClaimableBatch(2))
                .thenReturn(batch(1, 2), batch(3, 2), batch(5, 2), batch(7, 2));
        when(mapper.markSent(anyLong())).thenReturn(1);

        relay.relay();

        verify(mapper, times(3)).selectClaimableBatch(2);
        verify(mapper, times(3)).markProcessing(anyList(), eq(60));
        verify(publisher, times(6)).publish(any());
        assertEquals(6, meters.get("linkforge.outbox.sent").counter().count());
    }

    private static final class NoOpTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            // no-op
        }

        @Override
        public void rollback(TransactionStatus status) {
            // no-op
        }
    }
}
