package com.linkforge.link.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.link.entity.ShortLink;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LinkVersionMigrationIT {
    @Test
    void existingV16LinkGetsOneOrderedSnapshotWithUnknownActor() {
        try (var mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
                .withUrlParam("allowPublicKeyRetrieval", "true")
                .withUrlParam("useSSL", "false")
                .withTmpFs(Map.of("/var/lib/mysql", "rw"))
                .withStartupTimeout(Duration.ofMinutes(4))
                .withConnectTimeoutSeconds(240)) {
            mysql.start();
            var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
            var jdbc = new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("16").load().migrate();
            jdbc.update("""
                    INSERT INTO lf_short_link (id, tenant_id, code, original_url, created_by)
                    VALUES (12, 7, 'existing', 'https://example.com/base', 44)
                    """);
            jdbc.update("""
                    INSERT INTO lf_link_variant (tenant_id, link_id, variant_key, target_url, weight, match_rule)
                    VALUES (7, 12, 'z', 'https://example.com/z', 3, '{"devices":["mobile"]}'),
                           (7, 12, 'A', 'https://example.com/a', 1, NULL)
                    """);
            assertEquals(2, Flyway.configure().dataSource(source).target("18").load().migrate().migrationsExecuted);
            assertEquals(1L, jdbc.queryForObject("SELECT link_version FROM lf_short_link WHERE id=12", Long.class));
            var link = new ShortLink();
            link.setId(12L);
            link.setTenantId(7L);
            var snapshot = new LinkVersionHistory(jdbc, new ObjectMapper()).get(link, 1);
            assertEquals(LinkVersionHistory.Operation.MIGRATED, snapshot.operation());
            assertNull(snapshot.actorId());
            assertEquals("https://example.com/base", snapshot.originalUrl());
            assertEquals(List.of("z", "A"), snapshot.variants().stream().map(v -> v.key()).toList());
            assertEquals("{\"devices\":[\"mobile\"]}", snapshot.variants().get(0).matchRule());
        }
    }
}
