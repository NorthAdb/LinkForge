package com.linkforge.stats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.linkforge.AbstractIntegrationTest;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.stats.mq.ClickEvent;
import com.linkforge.stats.service.ClickLogReconciler;
import com.linkforge.stats.service.ClickStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.mq.async-click-enabled=true", "linkforge.mq.relay-enabled=false"
})
@ActiveProfiles("test")
class ClickVersionAttributionIT extends AbstractIntegrationTest {
    @Autowired
    private LinkForgeProperties properties;
    @Autowired
    private ClickStatsService stats;
    @Autowired
    private ClickLogReconciler reconciler;
    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void restoreClickMode() {
        properties.getMq().setSyncClickEnabled(true);
    }

    @Test
    void sameVariantKeyKeepsTwoPublishedVersionsAndAnUnknownLegacyBucket() throws Exception {
        String token = registerForToken();
        var created = postJson("/api/links", config("https://example.com/v1", null), token);
        assertEquals(200, created.getStatusCode().value(), created.getBody());
        String code = body(created).path("data").path("code").asText();

        assertMobileRedirect(code, "https://example.com/v1");
        var v1 = getEvent(code, 1);
        assertTrue(v1.getEventId().startsWith("log-"));
        reconciler.reconcile();
        // Sibling integration contexts may already have consumed the same event.
        // A manual replay must leave one dedup row either way.
        stats.consume(v1);
        assertFalse(stats.consume(v1));

        var published = patchJson("/api/links/" + code, config("https://example.com/v2", 1L), token);
        assertEquals(200, published.getStatusCode().value(), published.getBody());
        properties.getMq().setSyncClickEnabled(false);
        assertMobileRedirect(code, "https://example.com/v2");
        var v2 = getEvent(code, 2);
        assertFalse(v2.getEventId().startsWith("log-"));
        stats.consume(v2);
        assertFalse(stats.consume(v2));

        ObjectNode oldJson = om.valueToTree(v2);
        oldJson.remove("linkVersion");
        oldJson.put("eventId", unique("legacy-"));
        var legacy = om.treeToValue(oldJson, ClickEvent.class);
        assertTrue(stats.consume(legacy));
        assertFalse(stats.consume(legacy));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(3, report(token, code, "").path("totalClicks").asLong()));
        var report = report(token, code, "");
        var counts = new TreeMap<String, Long>();
        for (JsonNode bucket : report.path("buckets")) {
            assertEquals("A", bucket.path("variant").asText());
            counts.put(bucket.path("version").asText(), bucket.path("clicks").asLong());
        }
        assertEquals(Map.of("1", 1L, "2", 1L, "null", 1L), counts);
        assertTrue(report.path("from").isTextual());
        assertTrue(report.path("asOf").isTextual());
        assertFalse(report.path("timezone").asText().isBlank());
        var filtered = report(token, code, "&version=2");
        assertEquals(1, filtered.path("totalClicks").asLong());
        assertEquals(2, filtered.path("buckets").get(0).path("version").asLong());
        assertEquals(404, get("/api/links/" + code + "/stats/versions", registerForToken()).getStatusCode().value());
    }

    @Test
    void singleTargetHasAVersionAndNoVariantKey() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/single");
        assertEquals(302, get("/r/" + code, null).getStatusCode().value());
        assertEquals(1L, getEvent(code, 1).getLinkVersion());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(1, report(token, code, "").path("totalClicks").asLong()));
        var bucket = report(token, code, "").path("buckets").get(0);
        assertEquals(1, bucket.path("version").asLong());
        assertTrue(bucket.path("variant").isNull());
    }

    private void assertMobileRedirect(String code, String expected) {
        var response = getWithHeader("/r/" + code, null, "User-Agent", "Mozilla/5.0 (Android 13; Mobile)");
        assertEquals(302, response.getStatusCode().value(), response.getBody());
        assertEquals(expected, response.getHeaders().getLocation().toString());
    }

    private String config(String mobileTarget, Long expected) throws Exception {
        var body = om.createObjectNode();
        body.put("originalUrl", "https://example.com/base");
        if (expected != null) {
            body.put("expectedVersion", expected);
        }
        var variants = body.putArray("variants");
        variants.addObject().put("key", "A").put("url", mobileTarget).put("weight", 1)
                .put("matchRule", "{\"devices\":[\"mobile\"]}");
        variants.addObject().put("key", "D").put("url", "https://example.com/desktop").put("weight", 1)
                .put("matchRule", "{\"devices\":[\"desktop\"]}");
        return om.writeValueAsString(body);
    }

    private ClickEvent getEvent(String code, long version) throws Exception {
        String json = jdbc.queryForObject("""
                SELECT payload FROM lf_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.code'))=?
                  AND JSON_EXTRACT(payload,'$.linkVersion')=? ORDER BY id DESC LIMIT 1
                """, String.class, code, version);
        return om.readValue(json, ClickEvent.class);
    }

    private JsonNode report(String token, String code, String filter) throws Exception {
        var response = get("/api/links/" + code + "/stats/versions?days=1" + filter, token);
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        return body(response).path("data");
    }
}
