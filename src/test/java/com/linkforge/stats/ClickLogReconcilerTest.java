package com.linkforge.stats;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.ClickLog;
import com.linkforge.stats.mapper.ClickLogMapper;
import com.linkforge.stats.mq.ClickEvent;
import com.linkforge.stats.service.ClickLogReconciler;
import com.linkforge.stats.service.ClickStatsService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClickLogReconcilerTest {

    private final ClickLogMapper clickLogMapper = mock(ClickLogMapper.class);
    private final ClickStatsService clickStatsService = mock(ClickStatsService.class);
    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final ClickLogReconciler reconciler =
            new ClickLogReconciler(clickLogMapper, clickStatsService, properties);

    @Test
    void passesConfiguredLookbackCutoffAndConsumesReturnedRows() {
        properties.getMq().setAsyncClickEnabled(true);
        properties.getMq().setSyncClickEnabled(true);
        properties.getMq().setReconcileLookbackHours(24);

        ClickLog row = new ClickLog();
        row.setId(42L);
        row.setTenantId(7L);
        row.setLinkId(99L);
        row.setCode("abc1234");
        row.setIp("203.0.113.1");
        row.setClickedAt(LocalDateTime.now().minusMinutes(5));
        row.setLinkVersion(2L);
        when(clickLogMapper.selectUnconsumed(any(LocalDateTime.class), eq(500)))
                .thenReturn(List.of(row));

        LocalDateTime before = LocalDateTime.now().minusHours(24).minusSeconds(2);
        reconciler.reconcile();
        LocalDateTime after = LocalDateTime.now().minusHours(24).plusSeconds(2);

        ArgumentCaptor<LocalDateTime> cutoffCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(clickLogMapper).selectUnconsumed(cutoffCaptor.capture(), eq(500));
        LocalDateTime cutoff = cutoffCaptor.getValue();
        assertFalse(cutoff.isBefore(before), "cutoff too early: " + cutoff);
        assertFalse(cutoff.isAfter(after), "cutoff too late: " + cutoff);

        ArgumentCaptor<ClickEvent> eventCaptor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickStatsService).consume(eventCaptor.capture());
        assertEquals("log-42", eventCaptor.getValue().getEventId());
        assertEquals(99L, eventCaptor.getValue().getLinkId());
        assertEquals(2L, eventCaptor.getValue().getLinkVersion());
    }

    @Test
    void nonPositiveLookbackFallsBackToDefault168Hours() {
        properties.getMq().setAsyncClickEnabled(true);
        properties.getMq().setSyncClickEnabled(true);
        properties.getMq().setReconcileLookbackHours(0);
        when(clickLogMapper.selectUnconsumed(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of());

        LocalDateTime before = LocalDateTime.now().minusHours(168).minusSeconds(2);
        reconciler.reconcile();
        LocalDateTime after = LocalDateTime.now().minusHours(168).plusSeconds(2);

        ArgumentCaptor<LocalDateTime> cutoffCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(clickLogMapper).selectUnconsumed(cutoffCaptor.capture(), eq(500));
        LocalDateTime cutoff = cutoffCaptor.getValue();
        assertFalse(cutoff.isBefore(before), "fallback cutoff too early: " + cutoff);
        assertFalse(cutoff.isAfter(after), "fallback cutoff too late: " + cutoff);
    }

    @Test
    void skipsWhenAsyncOrSyncDisabled() {
        properties.getMq().setAsyncClickEnabled(false);
        properties.getMq().setSyncClickEnabled(true);
        reconciler.reconcile();

        properties.getMq().setAsyncClickEnabled(true);
        properties.getMq().setSyncClickEnabled(false);
        reconciler.reconcile();

        verify(clickLogMapper, never()).selectUnconsumed(any(), anyInt());
    }
}
