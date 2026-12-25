package com.linkforge.link.support;

import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.mapper.MaliciousHostMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class PhishingPolicyReloadTest {

    @TempDir
    Path tempDir;

    @Test
    void reloadRemovesDeletedFileDomainsWhileKeepingBaseProperties() throws Exception {
        Path blocklist = tempDir.resolve("blocklist.txt");
        Files.writeString(blocklist, """
                # initial file rules
                removed-block.test
                kept-block.test
                !warn removed-warn.test
                !warn kept-warn.test
                """);
        FileTime t1 = FileTime.from(Instant.now().minusSeconds(10));
        Files.setLastModifiedTime(blocklist, t1);

        LinkForgeProperties props = new LinkForgeProperties();
        props.getPhishing().setBlockDomains(List.of("prop-block.test"));
        props.getPhishing().setWarnDomains(List.of("prop-warn.test"));
        props.getPhishing().setBlocklistFile(blocklist.toString());

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        MaliciousHostSnapshot feed = new MaliciousHostSnapshot(mock(MaliciousHostMapper.class), props, meters);
        PhishingPolicy policy = new PhishingPolicy(props, meters, feed);
        policy.loadInitial();

        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://removed-block.test/a", true).action());
        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://kept-block.test/a", true).action());
        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://prop-block.test/a", true).action());
        assertEquals(TargetPolicy.Action.WARN, policy.evaluate("https://removed-warn.test/a", true).action());
        assertEquals(TargetPolicy.Action.WARN, policy.evaluate("https://kept-warn.test/a", true).action());
        assertEquals(TargetPolicy.Action.WARN, policy.evaluate("https://prop-warn.test/a", true).action());
        assertEquals(3, policy.blockCount());
        assertEquals(3, policy.warnCount());

        // Delete removed-block.test and removed-warn.test from the file and bump mtime
        Files.writeString(blocklist, """
                kept-block.test
                !warn kept-warn.test
                """);
        Files.setLastModifiedTime(blocklist, FileTime.from(t1.toInstant().plusSeconds(5)));

        policy.reload();

        assertEquals(TargetPolicy.Action.ALLOW, policy.evaluate("https://removed-block.test/a", true).action(),
                "deleted block domain must be removed immediately on reload");
        assertEquals(TargetPolicy.Action.ALLOW, policy.evaluate("https://removed-warn.test/a", true).action(),
                "deleted warn domain must be removed immediately on reload");
        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://kept-block.test/a", true).action());
        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://prop-block.test/a", true).action(),
                "properties-configured base block domain must remain after reload");
        assertEquals(TargetPolicy.Action.WARN, policy.evaluate("https://kept-warn.test/a", true).action());
        assertEquals(TargetPolicy.Action.WARN, policy.evaluate("https://prop-warn.test/a", true).action(),
                "properties-configured base warn domain must remain after reload");
        assertEquals(2, policy.blockCount());
        assertEquals(2, policy.warnCount());
    }

    @Test
    void reloadKeepsPreviousRulesWhenFileBecomesUnreadable() throws Exception {
        Path blocklist = tempDir.resolve("vanish.txt");
        Files.writeString(blocklist, "ephemeral.test\n");

        LinkForgeProperties props = new LinkForgeProperties();
        props.getPhishing().setBlocklistFile(blocklist.toString());

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        MaliciousHostSnapshot feed = new MaliciousHostSnapshot(mock(MaliciousHostMapper.class), props, meters);
        PhishingPolicy policy = new PhishingPolicy(props, meters, feed);
        policy.loadInitial();
        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://ephemeral.test/x", true).action());

        Files.delete(blocklist);
        policy.reload();

        assertEquals(TargetPolicy.Action.BLOCK, policy.evaluate("https://ephemeral.test/x", true).action(),
                "vanished file must keep previous rules (fail-safe)");
        assertEquals(1.0, meters.get("linkforge.phishing.reload").tag("result", "failed").counter().count());
    }
}
