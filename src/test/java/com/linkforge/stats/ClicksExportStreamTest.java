package com.linkforge.stats;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.mapper.LinkVariantMapper;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.stats.entity.ClickLog;
import com.linkforge.stats.mapper.ClickDailyMapper;
import com.linkforge.stats.mapper.ClickDimDailyMapper;
import com.linkforge.stats.mapper.ClickLogMapper;
import com.linkforge.stats.mapper.ConsumedEventMapper;
import com.linkforge.stats.service.ClickStatsService;
import com.linkforge.webhook.service.WebhookService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pure unit tests proving raw-click CSV export streams batch-by-batch directly into
 * the {@link java.io.OutputStream} with UTF-8 BOM, spreadsheet formula escaping,
 * bounded header truncation probing, and per-batch flushes.
 */
class ClicksExportStreamTest {

    private final ClickLogMapper clickLogMapper = mock(ClickLogMapper.class);
    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final ClickStatsService service = new ClickStatsService(
            mock(ConsumedEventMapper.class),
            mock(ClickDailyMapper.class),
            mock(ClickDimDailyMapper.class),
            clickLogMapper,
            mock(LinkVariantMapper.class),
            mock(ShortLinkMapper.class),
            properties,
            mock(WebhookService.class),
            mock(PlatformTransactionManager.class));

    private static List<ClickLog> batch(long startId, int count) {
        LocalDateTime ts = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
        List<ClickLog> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = startId + i;
            ClickLog row = new ClickLog();
            row.setId(id);
            row.setClickedAt(ts);
            row.setIp("203.0.113.1");
            row.setUserAgent(id == 1 ? "=1+1" : "UA-" + id);
            row.setReferer("https://example.com");
            row.setVariant("A");
            rows.add(row);
        }
        return rows;
    }

    @Test
    void streamsMultipleBatchesDirectlyToOutputStreamWithoutTruncation() throws IOException {
        properties.setClicksExportMaxRows(10_000);
        when(clickLogMapper.probeExportOverflow(eq(42L), any(), any(), eq(10_000))).thenReturn(null);
        when(clickLogMapper.selectExportBatch(eq(42L), any(), any(), eq(0L), eq(1000)))
                .thenReturn(batch(1, 1000));
        when(clickLogMapper.selectExportBatch(eq(42L), any(), any(), eq(1000L), eq(1000)))
                .thenReturn(batch(1001, 1000));
        when(clickLogMapper.selectExportBatch(eq(42L), any(), any(), eq(2000L), eq(1000)))
                .thenReturn(batch(2001, 500));

        ClickStatsService.ClicksExportStream plan = service.prepareClicksExport(42L, 30);
        assertFalse(plan.truncated());

        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        AtomicInteger flushes = new AtomicInteger();
        FilterOutputStream countingOut = new FilterOutputStream(raw) {
            @Override
            public void flush() throws IOException {
                flushes.incrementAndGet();
                super.flush();
            }
        };

        long exported = service.writeClicksExport(plan, countingOut);
        assertEquals(2500, exported);
        assertTrue(flushes.get() >= 3, "must flush after each streamed batch, saw " + flushes.get());

        String csv = raw.toString(StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("\uFEFFclicked_at,ip,user_agent,referer,variant\n"));
        assertTrue(csv.contains("'=1+1"), "formula payload must stay spreadsheet-escaped");
        assertFalse(csv.contains("# truncated"));
        assertEquals(2500, csv.lines().skip(1).count());
        verify(clickLogMapper, times(3)).selectExportBatch(eq(42L), any(), any(), anyLong(), eq(1000));
    }

    @Test
    void probesTruncationUpfrontAndCapsStreamedRows() throws IOException {
        properties.setClicksExportMaxRows(1500);
        when(clickLogMapper.probeExportOverflow(eq(99L), any(), any(), eq(1500))).thenReturn(1);
        when(clickLogMapper.selectExportBatch(eq(99L), any(), any(), eq(0L), eq(1000)))
                .thenReturn(batch(1, 1000));
        when(clickLogMapper.selectExportBatch(eq(99L), any(), any(), eq(1000L), eq(500)))
                .thenReturn(batch(1001, 500));

        ClickStatsService.ClicksExportStream plan = service.prepareClicksExport(99L, 30);
        assertTrue(plan.truncated(), "overflow probe must flag truncation before streaming begins");

        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        long exported = service.writeClicksExport(plan, raw);
        assertEquals(1500, exported);

        String csv = raw.toString(StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("\uFEFFclicked_at,ip,user_agent,referer,variant\n"));
        assertTrue(csv.endsWith("# truncated at 1500 rows\n"));
        long dataRows = csv.lines()
                .filter(line -> !line.startsWith("\uFEFFclicked_at") && !line.startsWith("#"))
                .count();
        assertEquals(1500, dataRows);
    }
}
