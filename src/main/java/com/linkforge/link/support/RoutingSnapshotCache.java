package com.linkforge.link.support;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Bounded process-local L1 cache for immutable {@code (linkId, linkVersion) -> Snapshot}
 * routing snapshots from {@code lf_link_version}.
 *
 * <p>Snapshots are append-only immutable: every edit, enable, disable, or rollback
 * increments {@code link_version} and resolves under a new key, so cached entries
 * never go stale and require zero cross-instance invalidation. Cold misses coalesce
 * behind {@link SingleFlight}; warm redirects serve directly from memory with zero
 * DB queries to {@code lf_link_version}.
 */
@Slf4j
@Component
public class RoutingSnapshotCache {

    private static final Duration EXPIRE_AFTER_ACCESS = Duration.ofMinutes(10);

    public record Key(long linkId, long linkVersion) {
    }

    private final LinkForgeProperties properties;
    private final MeterRegistry meterRegistry;
    private final Cache<Key, Snapshot> cache;

    public RoutingSnapshotCache(LinkForgeProperties properties, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        long maxSize = Math.max(1L, properties.getL1().getMaximumSize());
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterAccess(EXPIRE_AFTER_ACCESS)
                .build();
        log.info("routing snapshot L1 cache built (enabled={}, maximumSize={}, expireAfterAccess={})",
                properties.getL1().isEnabled(), maxSize, EXPIRE_AFTER_ACCESS);
    }

    public Snapshot getIfPresent(Key key) {
        if (!properties.getL1().isEnabled()) {
            return null;
        }
        Snapshot snapshot = cache.getIfPresent(key);
        meterRegistry.counter("linkforge.snapshot.l1", "result", snapshot != null ? "hit" : "miss").increment();
        return snapshot;
    }

    public void put(Key key, Snapshot snapshot) {
        if (properties.getL1().isEnabled() && snapshot != null) {
            cache.put(key, snapshot);
        }
    }
}
