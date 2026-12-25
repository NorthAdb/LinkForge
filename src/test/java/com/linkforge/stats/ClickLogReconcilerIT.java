package com.linkforge.stats;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.linkforge.AbstractIntegrationTest;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.entity.ClickDaily;
import com.linkforge.stats.entity.ClickDimDaily;
import com.linkforge.stats.entity.ClickLog;
import com.linkforge.stats.entity.ConsumedEvent;
import com.linkforge.stats.mapper.ClickDailyMapper;
import com.linkforge.stats.mapper.ClickDimDailyMapper;
import com.linkforge.stats.mapper.ClickLogMapper;
import com.linkforge.stats.mapper.ConsumedEventMapper;
import com.linkforge.stats.service.ClickLogReconciler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.mq.async-click-enabled=true", "linkforge.mq.relay-enabled=false"
})
@ActiveProfiles("test")
class ClickLogReconcilerIT extends AbstractIntegrationTest {

    @Autowired
    private ClickLogReconciler reconciler;
    @Autowired
    private ClickLogMapper clickLogMapper;
    @Autowired
    private ConsumedEventMapper consumedEventMapper;
    @Autowired
    private ClickDailyMapper clickDailyMapper;
    @Autowired
    private ClickDimDailyMapper clickDimDailyMapper;
    @Autowired
    private LinkForgeProperties properties;

    private final List<Long> insertedLogIds = new ArrayList<>();
    private final List<String> consumedEventIds = new ArrayList<>();
    private final List<Long> touchedLinkIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        properties.getMq().setReconcileLookbackHours(168);
        if (!consumedEventIds.isEmpty()) {
            consumedEventMapper.delete(new LambdaQueryWrapper<ConsumedEvent>()
                    .in(ConsumedEvent::getEventId, consumedEventIds));
            consumedEventIds.clear();
        }
        if (!insertedLogIds.isEmpty()) {
            clickLogMapper.delete(new LambdaQueryWrapper<ClickLog>()
                    .in(ClickLog::getId, insertedLogIds));
            insertedLogIds.clear();
        }
        if (!touchedLinkIds.isEmpty()) {
            clickDailyMapper.delete(new LambdaQueryWrapper<ClickDaily>()
                    .in(ClickDaily::getLinkId, touchedLinkIds));
            clickDimDailyMapper.delete(new LambdaQueryWrapper<ClickDimDaily>()
                    .in(ClickDimDaily::getLinkId, touchedLinkIds));
            touchedLinkIds.clear();
        }
    }

    @Test
    void reconcilesOnlyUnconsumedSyncRowsWithinLookbackWindow() throws Exception {
        var reg = postJson("/api/auth/register", om.writeValueAsString(java.util.Map.of(
                "tenantName", unique("rec"),
                "username", unique("u"),
                "password", "it-pass-123456")), null);
        assertEquals(200, reg.getStatusCode().value(), reg.getBody());
        var regData = body(reg).path("data");
        String token = regData.path("token").asText();
        long tenantId = regData.path("tenantId").asLong();

        String code = createLink(token, "https://example.com/reconcile-" + System.currentTimeMillis());
        long linkId = body(get("/api/links/" + code, token)).path("data").path("id").asLong();
        touchedLinkIds.add(linkId);

        LocalDateTime now = LocalDateTime.now();

        // Place in-window test rows ~1h in the past (still well inside 168h and 2h windows)
        // so they sort ahead of any recent clicks left in the shared IT DB by other tests.
        // 1. Recent unconsumed sync row (inside default 168h window) -> MUST be reconciled
        ClickLog recent = insertLog(tenantId, linkId, code, now.minusMinutes(70), null);
        // 2. Old unconsumed sync row (outside default 168h window) -> MUST be skipped
        ClickLog stale = insertLog(tenantId, linkId, code, now.minusHours(200), null);
        // 3. Recent consumer-backfilled row (non-null eventId) -> MUST be skipped
        ClickLog backfilled = insertLog(tenantId, linkId, code, now.minusMinutes(65), UUID.randomUUID().toString());
        // 4. Recent already-consumed sync row -> MUST be skipped by selectUnconsumed
        ClickLog alreadyConsumed = insertLog(tenantId, linkId, code, now.minusMinutes(60), null);
        String alreadyEventId = "log-" + alreadyConsumed.getId();
        ConsumedEvent marker = new ConsumedEvent();
        marker.setEventId(alreadyEventId);
        marker.setConsumedAt(now.minusMinutes(59));
        consumedEventMapper.insert(marker);
        consumedEventIds.add(alreadyEventId);

        // Verify mapper query directly before reconcile()
        List<ClickLog> candidates = clickLogMapper.selectUnconsumed(now.minusHours(168), 500);
        List<Long> candidateIds = candidates.stream().map(ClickLog::getId).toList();
        assertTrue(candidateIds.contains(recent.getId()), "recent sync row must be selected");
        assertFalse(candidateIds.contains(stale.getId()), "row older than cutoff must be excluded");
        assertFalse(candidateIds.contains(backfilled.getId()), "non-null event_id row must be excluded");
        assertFalse(candidateIds.contains(alreadyConsumed.getId()), "already-consumed row must be excluded");

        reconciler.reconcile();
        consumedEventIds.add("log-" + recent.getId());

        assertNotNull(consumedEventMapper.selectById("log-" + recent.getId()),
                "recent unconsumed row must be reconciled");
        assertNull(consumedEventMapper.selectById("log-" + stale.getId()),
                "stale row older than lookback window must not be reconciled");
        assertNull(consumedEventMapper.selectById("log-" + backfilled.getId()),
                "backfilled row with UUID event_id must not be reconciled as log-{id}");
        assertEquals(1L, clickDailyMapper.sumClicks(linkId),
                "only the single recent unconsumed row should be counted");

        // Tighter custom lookback window (2 hours): 3h-old row is skipped, 55m-old row is reconciled
        properties.getMq().setReconcileLookbackHours(2);
        ClickLog outsideCustom = insertLog(tenantId, linkId, code, now.minusHours(3), null);
        ClickLog insideCustom = insertLog(tenantId, linkId, code, now.minusMinutes(55), null);

        reconciler.reconcile();
        consumedEventIds.add("log-" + insideCustom.getId());

        assertNotNull(consumedEventMapper.selectById("log-" + insideCustom.getId()),
                "row inside custom 2h window must be reconciled");
        assertNull(consumedEventMapper.selectById("log-" + outsideCustom.getId()),
                "row outside custom 2h window must be skipped");
        assertEquals(2L, clickDailyMapper.sumClicks(linkId));
    }

    private ClickLog insertLog(long tenantId, long linkId, String code, LocalDateTime clickedAt, String eventId) {
        ClickLog row = new ClickLog();
        row.setTenantId(tenantId);
        row.setLinkId(linkId);
        row.setCode(code);
        row.setIp("203.0.113.10");
        row.setUserAgent("reconcile-it");
        row.setClickedAt(clickedAt);
        row.setLinkVersion(1L);
        row.setEventId(eventId);
        clickLogMapper.insert(row);
        insertedLogIds.add(row.getId());
        return row;
    }
}
