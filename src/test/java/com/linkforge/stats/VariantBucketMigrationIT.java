package com.linkforge.stats;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VariantBucketMigrationIT {

    @Test
    void repairsOnlyWindowsFullyExplainedByConsumedDetail() throws Exception {
        try (var mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
                .withDatabaseName("linkforge")
                .withUsername("linkforge")
                .withPassword("linkforge_test")
                .withUrlParam("allowPublicKeyRetrieval", "true")
                .withUrlParam("useSSL", "false")
                .withTmpFs(Map.of("/var/lib/mysql", "rw"))
                .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci")
                .withStartupTimeout(Duration.ofMinutes(4))) {
            mysql.start();
            var dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
            var jdbc = new JdbcTemplate(dataSource);
            Flyway.configure().dataSource(dataSource).target("15").load().migrate();
            jdbc.update("""
                    INSERT INTO lf_click_dim_daily (tenant_id, link_id, stat_date, dim_type, dim_value, clicks)
                    VALUES (1, 7, '2026-11-01','variant','A',5),
                           (1, 7, '2026-11-02','variant','A',4),
                           (1, 7, '2026-11-03','variant','a',3),
                           (1, 7, '2026-11-01','referer_host','Example.com',1)
                    """);
            jdbc.update("""
                    INSERT INTO lf_click_dim_daily (tenant_id, link_id, stat_date, dim_type, dim_value, clicks)
                    VALUES (1, 7, '2026-11-01','referer_host','example.com',1)
                    ON DUPLICATE KEY UPDATE clicks = clicks + 1
                    """);
            for (int i = 1; i <= 7; i++) {
                jdbc.update("""
                        INSERT INTO lf_click_log (id, tenant_id, link_id, code, clicked_at, variant, event_id)
                        VALUES (?,1,7,'fixture',?,?,?)
                        """, i, i <= 6 ? "2026-11-01" : "2026-11-02",
                        i <= 2 || i == 6 ? "A" : "a", i <= 2 ? null : "fixture-" + i);
                if (i != 6) {
                    jdbc.update("INSERT INTO lf_consumed_event (event_id) VALUES (?)",
                            i <= 2 ? "log-" + i : "fixture-" + i);
                }
            }
            assertEquals(1, Flyway.configure().dataSource(dataSource).target("16").load().migrate().migrationsExecuted);

            mysql.copyFileToContainer(MountableFile.forHostPath("ops/sql/rebuild-variant-buckets.sql"),
                    "/tmp/rebuild-variant-buckets.sql");
            String report = repair(mysql);
            assertEquals(List.of("1\t7\t2026-11-01\t5\t5\tREBUILT",
                            "1\t7\t2026-11-02\t4\t1\tUNRECOVERABLE",
                            "1\t7\t2026-11-03\t3\t0\tUNRECOVERABLE"), report.lines().toList());
            System.out.println("Variant repair windows (tenant, link, day, aggregate, detail, status):\n" + report);
            assertEquals(List.of("2026-11-01 A 2", "2026-11-01 a 3", "2026-11-02 A 4", "2026-11-03 a 3"),
                    variantRows(jdbc));
            String snapshot = """
                    SELECT id, tenant_id, link_id, stat_date, dim_type, dim_value, clicks,
                           created_at, updated_at, HEX(variant_key_bytes) AS exact_key
                    FROM lf_click_dim_daily ORDER BY id
                    """;
            var afterFirstRun = jdbc.queryForList(snapshot);
            assertEquals(report, repair(mysql));
            assertEquals(afterFirstRun, jdbc.queryForList(snapshot));

            jdbc.update("""
                    INSERT INTO lf_click_dim_daily (tenant_id, link_id, stat_date, dim_type, dim_value, clicks)
                    VALUES (1, 7, '2026-11-02','referer_host','EXAMPLE.COM',1)
                    """);
            assertEquals(List.of(3L), jdbc.queryForList("""
                    SELECT SUM(clicks)
                    FROM lf_click_dim_daily WHERE link_id = 7 AND dim_type = 'referer_host'
                    GROUP BY dim_value
                    """, Long.class));
        }
    }

    private String repair(MySQLContainer<?> mysql) throws Exception {
        var result = mysql.execInContainer("sh", "-c", """
                MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB --user="$MYSQL_USER" "$MYSQL_DATABASE" \
                  < /tmp/rebuild-variant-buckets.sql
                """);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout().strip();
    }

    private List<String> variantRows(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT CONCAT(stat_date, ' ', dim_value, ' ', clicks)
                FROM lf_click_dim_daily WHERE link_id = 7 AND dim_type = 'variant'
                ORDER BY stat_date, BINARY dim_value
                """, String.class);
    }
}
