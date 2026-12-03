package com.linkforge.link;

import com.linkforge.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.rate-limit.key-prefix=linkforge:rl:it-p3:",
        "linkforge.rate-limit.register-max=1000",
        "linkforge.rate-limit.create-max=200",
        "linkforge.rate-limit.redirect-max=1000"
})
@ActiveProfiles("test")
class CreateIdempotencyAndConcurrencyIT extends AbstractIntegrationTest {

    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void idempotencyKeyReplaysSameLink() throws Exception {
        String token = registerForToken();
        String url = "https://example.com/idem-" + System.currentTimeMillis();
        String json = om.writeValueAsString(Map.of("originalUrl", url));

        var first = postJsonWithHeader("/api/links", json, token, "Idempotency-Key", "k-fixed");
        assertEquals(200, first.getStatusCode().value(), first.getBody());
        String code = body(first).path("data").path("code").asText();

        var replay = postJsonWithHeader("/api/links", json, token, "Idempotency-Key", "k-fixed");
        assertEquals(200, replay.getStatusCode().value(), replay.getBody());
        assertEquals(code, body(replay).path("data").path("code").asText(), "replay must return the same link");

        var list = get("/api/links?page=1&size=100", token);
        assertEquals(1, body(list).path("data").path("total").asLong(), "one physical row expected");
    }

    @Test
    void retryAfterCommittedCreateSurvivesLossOfRedisResult() throws Exception {
        var registration = postJson("/api/auth/register", om.writeValueAsString(Map.of(
                "tenantName", unique("t"), "username", unique("u"), "password", "it-pass-123456")), null);
        assertEquals(200, registration.getStatusCode().value(), registration.getBody());
        var account = body(registration).path("data");
        String token = account.path("token").asText();
        String key = "lost-result";
        String json = om.writeValueAsString(Map.of("originalUrl", "https://example.com/retry-after-commit"));

        var first = postJsonWithHeader("/api/links", json, token, "Idempotency-Key", key);
        assertEquals(200, first.getStatusCode().value(), first.getBody());
        var original = body(first).path("data");

        // A lost client response followed by loss of the cache entry must still be replayable.
        redis.delete("linkforge:rl:it-p3:idem:" + account.path("userId").asLong() + ":" + key);
        var retry = postJsonWithHeader("/api/links", json, token, "Idempotency-Key", key);
        assertEquals(200, retry.getStatusCode().value(), retry.getBody());
        assertEquals(original, body(retry).path("data"), "retry must return the committed create result");

        var links = get("/api/links?page=1&size=100", token);
        assertEquals(1, body(links).path("data").path("total").asLong());
    }

    @Test
    void failedCreateDoesNotBindTheKeyAndAnEditedLinkStillReplaysItsOriginalResponse() throws Exception {
        String token = registerForToken();
        String takenCode = createLink(token, "https://example.com/already-taken");
        String request = om.writeValueAsString(Map.of("originalUrl", "https://example.com/original"));
        String collision = om.writeValueAsString(Map.of(
                "originalUrl", "https://example.com/original", "customCode", takenCode));
        String key = "failed-create";
        var failed = postJsonWithHeader("/api/links", collision, token, "Idempotency-Key", key);
        assertEquals(409, failed.getStatusCode().value(), failed.getBody());

        var created = postJsonWithHeader("/api/links", request, token, "Idempotency-Key", key);
        assertEquals(200, created.getStatusCode().value(), created.getBody());
        var original = body(created).path("data");
        var updated = patchJson("/api/links/" + original.path("code").asText(),
                "{\"originalUrl\":\"https://example.com/updated\"}", token);
        assertEquals(200, updated.getStatusCode().value(), updated.getBody());

        var replay = postJsonWithHeader("/api/links", request, token, "Idempotency-Key", key);
        assertEquals(200, replay.getStatusCode().value(), replay.getBody());
        assertEquals(original, body(replay).path("data"));
        assertEquals(2, body(get("/api/links?page=1&size=100", token)).path("data").path("total").asInt());
    }

    @Test
    void sameKeyIsScopedToTheCallerAndCanBeReusedAfterExpiry() throws Exception {
        String firstToken = registerForToken();
        String secondToken = registerForToken();
        String request = "{\"originalUrl\":\"https://example.com/idempotency-scope\"}";
        String key = "scoped-key";
        var first = postJsonWithHeader("/api/links", request, firstToken, "Idempotency-Key", key);
        var second = postJsonWithHeader("/api/links", request, secondToken, "Idempotency-Key", key);
        assertEquals(200, first.getStatusCode().value(), first.getBody());
        assertEquals(200, second.getStatusCode().value(), second.getBody());
        long firstId = body(first).path("data").path("id").asLong();
        assertNotEquals(firstId, body(second).path("data").path("id").asLong());

        assertEquals(1, jdbc.update("""
                UPDATE lf_link_create_idempotency SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
                WHERE link_id = ?
                """, firstId));
        var reused = postJsonWithHeader("/api/links", request, firstToken, "Idempotency-Key", key);
        assertEquals(200, reused.getStatusCode().value(), reused.getBody());
        assertNotEquals(firstId, body(reused).path("data").path("id").asLong());
        assertTrue(body(reused).path("data").path("id").asLong() > 0);
    }

    @Test
    void concurrentSameKeyCreatesSingleLink() throws Exception {
        String token = registerForToken();
        String json = om.writeValueAsString(Map.of("originalUrl",
                "https://example.com/conc-idem-" + System.currentTimeMillis()));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> {
                    var resp = postJsonWithHeader("/api/links", json, token, "Idempotency-Key", "k-conc");
                    assertEquals(200, resp.getStatusCode().value(), resp.getBody());
                    return body(resp).path("data").path("code").asText();
                });
            }
            Set<String> codes = new HashSet<>();
            for (Future<String> f : pool.invokeAll(calls)) {
                codes.add(f.get());
            }
            assertEquals(1, codes.size(), "all concurrent replays must see one code: " + codes);
        } finally {
            pool.shutdownNow();
        }

        var list = get("/api/links?page=1&size=100", token);
        assertEquals(1, body(list).path("data").path("total").asLong());
    }

    @Test
    void parallelCreatesYieldDistinctCodes() throws Exception {
        String token = registerForToken();
        String base = "https://example.com/par-" + System.currentTimeMillis() + "-";

        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                int idx = i;
                calls.add(() -> {
                    var resp = postJson("/api/links",
                            om.writeValueAsString(Map.of("originalUrl", base + idx)), token);
                    assertEquals(200, resp.getStatusCode().value(), resp.getBody());
                    return body(resp).path("data").path("code").asText();
                });
            }
            Set<String> codes = new HashSet<>();
            for (Future<String> f : pool.invokeAll(calls)) {
                codes.add(f.get());
            }
            assertEquals(30, codes.size(), "no duplicate codes allowed under parallel creates");
        } finally {
            pool.shutdownNow();
        }

        var list = get("/api/links?page=1&size=100", token);
        assertEquals(30, body(list).path("data").path("total").asLong());
    }

    @Test
    void withoutKeyCreatesSeparateLinks() throws Exception {
        String token = registerForToken();
        String url = "https://example.com/nokey-" + System.currentTimeMillis();
        assertNotEquals(createLink(token, url), createLink(token, url));
    }

    @Test
    void stalePendingKeyReturns503InsteadOfSecondLink() throws Exception {
        var reg = postJson("/api/auth/register", om.writeValueAsString(Map.of(
                "tenantName", unique("t"), "username", unique("u"), "password", "it-pass-123456")), null);
        long userId = body(reg).path("data").path("userId").asLong();
        String token = body(reg).path("data").path("token").asText();

        // simulate a winner that vanished between SETNX and writing its final code
        redis.opsForValue().set("linkforge:rl:it-p3:idem:" + userId + ":it-stale",
                "pending", Duration.ofSeconds(60));

        var resp = postJsonWithHeader("/api/links",
                om.writeValueAsString(Map.of("originalUrl", "https://example.com/stale")),
                token, "Idempotency-Key", "it-stale");
        assertEquals(503, resp.getStatusCode().value(), resp.getBody());
        assertEquals(503, body(resp).path("code").asInt());

        var list = get("/api/links?page=1&size=100", token);
        assertEquals(0, body(list).path("data").path("total").asLong(),
                "no second link may be minted behind a stuck pending key");
    }
}
