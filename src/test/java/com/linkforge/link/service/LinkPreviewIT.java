package com.linkforge.link.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.linkforge.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LinkPreviewIT extends AbstractIntegrationTest {
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void draftUsesTheSameWeightsAndOvernightCandidatesAsRouting() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/default");
        var draft = Map.of("originalUrl", "https://example.com/default", "variants", List.of(
                Map.of("key", "A", "url", "https://example.com/a", "weight", 1, "matchRule", """
                        {"devices":["mobile"],"languages":["zh"],"timeWindows":[
                         {"from":"23:00","to":"02:00","tz":"Asia/Shanghai","weekdays":[1]}]}
                        """),
                Map.of("key", "B", "url", "https://example.com/b", "weight", 3, "matchRule", """
                        {"devices":["mobile"],"os":["android"]}
                        """)));
        var payload = new LinkedHashMap<String, Object>();
        payload.put("draft", draft);
        payload.put("device", "mobile");
        payload.put("os", "android");
        payload.put("language", "zh-CN");
        payload.put("at", "2026-12-08T01:00:00+08:00");

        var both = preview(code, token, payload);
        assertTrue(both.path("fallback").isNull());
        assertEquals(List.of(0.25, 0.75), probabilities(both));

        payload.put("at", "2026-12-08T03:00:00+08:00");
        var single = preview(code, token, payload);
        assertEquals(List.of(1.0), probabilities(single));
        assertEquals("B", single.path("candidates").get(0).path("key").asText());

        payload.put("device", "desktop");
        var none = preview(code, token, payload);
        assertEquals("NO_MATCH_USE_ALL", none.path("fallback").asText());
        assertEquals(List.of(0.25, 0.75), probabilities(none));
    }

    @Test
    void previewReadsHistoricalVersionWithoutWritingClickRecords() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/first");
        var published = patchJson("/api/links/" + code, """
                {"expectedVersion":1,"originalUrl":"https://example.com/new",
                 "variants":[{"key":"A","url":"https://example.com/one","weight":1}]}
                """, token);
        assertEquals(200, published.getStatusCode().value(), published.getBody());
        long linkId = body(published).path("data").path("id").asLong();
        long tenantId = jdbc.queryForObject("SELECT tenant_id FROM lf_short_link WHERE id=?", Long.class, linkId);
        var counts = clickSideEffects(linkId, tenantId);
        var payload = Map.of("version", 1, "device", "mobile", "os", "android",
                "at", "2026-12-08T01:00:00+08:00");

        var historical = preview(code, token, payload);
        assertEquals(1, historical.path("version").asLong());
        assertEquals("https://example.com/first", historical.path("originalUrl").asText());
        assertEquals("SINGLE_TARGET", historical.path("fallback").asText());
        assertTrue(historical.path("candidates").isEmpty());
        assertEquals(counts, clickSideEffects(linkId, tenantId));
        var forbidden = postJson("/api/links/" + code + "/preview",
                om.writeValueAsString(payload), registerForToken());
        assertEquals(404, forbidden.getStatusCode().value());
    }

    private List<Long> clickSideEffects(long linkId, long tenantId) {
        return List.of(
                jdbc.queryForObject("SELECT COUNT(*) FROM lf_click_log WHERE link_id=?", Long.class, linkId),
                jdbc.queryForObject("SELECT COUNT(*) FROM lf_outbox WHERE JSON_EXTRACT(payload, '$.linkId')=?",
                        Long.class, linkId),
                jdbc.queryForObject("SELECT COUNT(*) FROM lf_webhook_delivery WHERE tenant_id=?",
                        Long.class, tenantId));
    }

    private JsonNode preview(String code, String token, Map<String, ?> payload) throws Exception {
        var response = postJson("/api/links/" + code + "/preview", om.writeValueAsString(payload), token);
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        return body(response).path("data");
    }

    private List<Double> probabilities(JsonNode preview) {
        var candidates = new java.util.ArrayList<Double>();
        for (JsonNode node : preview.path("candidates")) {
            candidates.add(node.path("probability").asDouble());
        }
        return candidates;
    }
}
