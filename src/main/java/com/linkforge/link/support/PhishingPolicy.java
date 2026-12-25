package com.linkforge.link.support;

import com.linkforge.config.LinkForgeProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Holds the immutable TargetPolicy snapshot and hot-reloads the optional blocklist
 * file by mtime. A broken or vanished file keeps the previous snapshot (fail-safe
 * direction: stale rules beat no rules) and counts reload{result=failed}. There is
 * no HTTP management API on purpose — tenants must not edit a global list.
 */
@Slf4j
@Component
public class PhishingPolicy {

    private final LinkForgeProperties properties;
    private final MeterRegistry meterRegistry;
    private final MaliciousHostSnapshot maliciousHostSnapshot;
    /** Immutable properties-only base sets captured at construction time; reload()
     * unions the freshly parsed file ONLY against these base sets so removed file
     * entries disappear immediately instead of accumulating forever. */
    private final Set<String> baseBlock;
    private final Set<String> baseWarn;

    private volatile TargetPolicy.Config snapshot = TargetPolicy.Config.EMPTY;
    /** The local lists only (properties ∪ blocklist file). The feed hosts live in
     * {@link #snapshot}'s third set and are merged from this base, so a feed host
     * can never leak into the local block set and steal its reason attribution. */
    private volatile TargetPolicy.Config localConfig = TargetPolicy.Config.EMPTY;
    private volatile FileTime fileMtime;

    public PhishingPolicy(LinkForgeProperties properties,
                          MeterRegistry meterRegistry,
                          MaliciousHostSnapshot maliciousHostSnapshot) {
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.maliciousHostSnapshot = maliciousHostSnapshot;
        this.baseBlock = Set.copyOf(normalize(properties.getPhishing().getBlockDomains()));
        this.baseWarn = Set.copyOf(normalize(properties.getPhishing().getWarnDomains()));
    }

    @PostConstruct
    void loadInitial() {
        Set<String> fileBlock = new LinkedHashSet<>();
        Set<String> fileWarn = new LinkedHashSet<>();
        if (fileConfigured() && parseFile(fileBlock, fileWarn)) {
            fileMtime = mtimeOf(Path.of(properties.getPhishing().getBlocklistFile()));
        }
        localConfig = mergeWithBase(fileBlock, fileWarn);
        snapshot = withFeed(localConfig);
        registerGauges();
        log.info("phishing policy loaded: {} block / {} warn domains", blockCount(), warnCount());
    }

    /** Batch 3b: re-merge the feed snapshot into the verdict config. Called by
     * the feed sync after every successful ingest (and safe to call any time —
     * with the feed off the snapshot is empty and this is a no-op in effect). */
    public void refreshFeedHosts() {
        snapshot = withFeed(localConfig);
    }

    private TargetPolicy.Config withFeed(TargetPolicy.Config local) {
        return new TargetPolicy.Config(local.blockDomains(), local.warnDomains(),
                maliciousHostSnapshot.hosts());
    }

    public TargetPolicy.Verdict evaluate(String url, boolean forCreate) {
        if (!properties.getPhishing().isEnabled()) {
            return TargetPolicy.Verdict.ALLOW;
        }
        return TargetPolicy.evaluate(url, snapshot, forCreate);
    }

    public int blockCount() {
        return snapshot.blockDomains().size();
    }

    public int warnCount() {
        return snapshot.warnDomains().size();
    }

    /** Reload the blocklist file now; also the scheduled entry point. Public so ITs
     * can drive it deterministically instead of sleeping a reload interval. */
    @Scheduled(fixedDelayString = "${linkforge.phishing.reload-interval-ms:30000}",
            initialDelayString = "${linkforge.phishing.reload-interval-ms:30000}")
    public void reload() {
        if (!fileConfigured()) {
            return;
        }
        Path path = Path.of(properties.getPhishing().getBlocklistFile());
        FileTime mtime = mtimeOf(path);
        if (mtime != null && mtime.equals(fileMtime)) {
            meterRegistry.counter("linkforge.phishing.reload", "result", "unchanged").increment();
            return;
        }
        Set<String> fileBlock = new LinkedHashSet<>();
        Set<String> fileWarn = new LinkedHashSet<>();
        if (!parseFile(fileBlock, fileWarn)) {
            return;
        }
        localConfig = mergeWithBase(fileBlock, fileWarn);
        snapshot = withFeed(localConfig);
        fileMtime = mtime;
        meterRegistry.counter("linkforge.phishing.reload", "result", "ok").increment();
        log.info("phishing blocklist file reloaded: {} block / {} warn domains", blockCount(), warnCount());
    }

    private boolean fileConfigured() {
        return properties.getPhishing().getBlocklistFile() != null
                && !properties.getPhishing().getBlocklistFile().isBlank();
    }

    /** Parses the file into the given sets; on any failure counts reload{result=failed}
     * and returns false so the caller keeps the previous snapshot. */
    private boolean parseFile(Set<String> fileBlock, Set<String> fileWarn) {
        Path path = Path.of(properties.getPhishing().getBlocklistFile());
        try {
            for (String raw : Files.readAllLines(path)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("!warn ")) {
                    fileWarn.add(TargetPolicy.normalizeEntry(line.substring("!warn ".length())));
                } else {
                    fileBlock.add(TargetPolicy.normalizeEntry(line));
                }
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            log.warn("phishing blocklist {} unreadable, keeping previous rules: {}",
                    path, ex.getMessage());
            meterRegistry.counter("linkforge.phishing.reload", "result", "failed").increment();
            return false;
        }
    }

    private static FileTime mtimeOf(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException ex) {
            return null;
        }
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> merged = new LinkedHashSet<>(a);
        merged.addAll(b);
        return Set.copyOf(merged);
    }

    private TargetPolicy.Config mergeWithBase(Set<String> fileBlock, Set<String> fileWarn) {
        return new TargetPolicy.Config(
                union(baseBlock, fileBlock),
                union(baseWarn, fileWarn));
    }

    private static Set<String> normalize(java.util.List<String> entries) {
        if (entries == null) {
            return Set.of();
        }
        return entries.stream()
                .filter(entry -> entry != null && !entry.isBlank())
                .map(TargetPolicy::normalizeEntry)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void registerGauges() {
        Gauge.builder("linkforge.phishing.rules", this, p -> p.blockCount())
                .tag("level", "block").register(meterRegistry);
        Gauge.builder("linkforge.phishing.rules", this, p -> p.warnCount())
                .tag("level", "warn").register(meterRegistry);
    }
}
