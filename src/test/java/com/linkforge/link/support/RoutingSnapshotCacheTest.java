package com.linkforge.link.support;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.service.LinkVersionHistory.Operation;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class RoutingSnapshotCacheTest {

    @Test
    void cachesImmutableSnapshotsByLinkIdAndVersion() {
        LinkForgeProperties props = new LinkForgeProperties();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RoutingSnapshotCache cache = new RoutingSnapshotCache(props, meters);

        RoutingSnapshotCache.Key v1Key = new RoutingSnapshotCache.Key(10L, 1L);
        RoutingSnapshotCache.Key v2Key = new RoutingSnapshotCache.Key(10L, 2L);
        Snapshot v1 = new Snapshot(1L, 7L, Operation.CREATE, null, LocalDateTime.now(),
                "https://example.com/v1", List.of());
        Snapshot v2 = new Snapshot(2L, 7L, Operation.PATCH, null, LocalDateTime.now(),
                "https://example.com/v2", List.of());

        assertNull(cache.getIfPresent(v1Key));
        cache.put(v1Key, v1);
        assertSame(v1, cache.getIfPresent(v1Key));
        assertNull(cache.getIfPresent(v2Key), "a bumped version must miss and never read a prior snapshot");
        cache.put(v2Key, v2);
        assertSame(v2, cache.getIfPresent(v2Key));
        assertSame(v1, cache.getIfPresent(v1Key), "prior immutable snapshot remains distinct");

        assertEquals(3.0, meters.get("linkforge.snapshot.l1").tag("result", "hit").counter().count());
        assertEquals(2.0, meters.get("linkforge.snapshot.l1").tag("result", "miss").counter().count());
    }

    @Test
    void disabledL1BypassesCacheAndCounters() {
        LinkForgeProperties props = new LinkForgeProperties();
        props.getL1().setEnabled(false);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RoutingSnapshotCache cache = new RoutingSnapshotCache(props, meters);

        RoutingSnapshotCache.Key key = new RoutingSnapshotCache.Key(10L, 1L);
        Snapshot v1 = new Snapshot(1L, 7L, Operation.CREATE, null, LocalDateTime.now(),
                "https://example.com/v1", List.of());
        cache.put(key, v1);

        assertNull(cache.getIfPresent(key));
        assertNull(meters.find("linkforge.snapshot.l1").counter());
    }
}
