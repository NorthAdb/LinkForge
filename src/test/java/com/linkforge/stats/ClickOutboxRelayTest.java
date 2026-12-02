package com.linkforge.stats;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.Outbox;
import com.linkforge.stats.mapper.OutboxMapper;
import com.linkforge.stats.mq.ClickEventPublisher;
import com.linkforge.stats.service.ClickOutboxRelay;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClickOutboxRelayTest {
    private final OutboxMapper mapper = mock(OutboxMapper.class);
    private final ClickEventPublisher publisher = mock(ClickEventPublisher.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final ClickOutboxRelay relay = new ClickOutboxRelay(mapper, publisher, new ObjectMapper(), properties, meters);

    ClickOutboxRelayTest() {
        Outbox row = new Outbox();
        row.setId(1L);
        row.setEventId("stable-event");
        row.setAttempts(0);
        row.setPayload("{\"eventId\":\"stable-event\"}");
        properties.getMq().setAsyncClickEnabled(true);
        when(mapper.selectPendingBatch(anyInt())).thenReturn(List.of(row));
    }

    @Test
    void countsOnlyTheRelayWhichChangesTheRow() {
        when(mapper.markSent(1L)).thenReturn(1, 0);
        relay.relay();
        relay.relay();
        assertEquals(1, meters.get("linkforge.outbox.sent").counter().count());
    }

    @Test
    void failedPublishSchedulesRetryWithoutMarkingSent() {
        doThrow(new IllegalStateException("publisher confirm failed")).when(publisher).publish(any());
        relay.relay();
        verify(mapper).markRetry(1L, 1L);
        verify(mapper, never()).markSent(1L);
    }
}
