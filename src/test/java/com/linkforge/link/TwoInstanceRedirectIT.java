package com.linkforge.link;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.LinkForgeApplication;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.link.support.ShortLinkRowLoader;
import com.linkforge.link.support.UrlLocalCache;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TwoInstanceRedirectIT extends AbstractIntegrationTest {
    @Autowired
    private StringRedisTemplate redis;
    @SpyBean
    private ShortLinkRowLoader rowLoader;

    private final HttpClient http = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext peer;
    private String peerUrl;

    @BeforeAll
    void startPeer() {
        peer = (ServletWebServerApplicationContext) new SpringApplicationBuilder(LinkForgeApplication.class)
                .profiles("test").run("--server.port=0",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword(),
                        "--spring.datasource.hikari.maximum-pool-size=4",
                        "--spring.data.redis.host=" + REDIS.getHost(),
                        "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--spring.rabbitmq.host=" + RABBIT.getHost(),
                        "--spring.rabbitmq.port=" + RABBIT.getMappedPort(5672),
                        "--spring.rabbitmq.username=linkforge", "--spring.rabbitmq.password=linkforge_pass",
                        "--linkforge.rate-limit.key-prefix=linkforge:rl:it-route-peer:",
                        "--linkforge.phishing.block-domains=blocked.example.com");
        peerUrl = "http://localhost:" + peer.getWebServer().getPort();
    }

    @AfterAll
    void closePeer() {
        if (peer != null) {
            peer.close();
        }
    }

    @Test
    void peerLearnsCreationViaCacheBusClearsAbsentAndReadsCommittedDisable() throws Exception {
        String token = registerForToken();
        String target = "https://example.com/two-instance";
        String customCode = "tw" + Long.toString(System.nanoTime(), 36);
        // Simulate a prior negative cache entry before the custom code was created.
        redis.opsForValue().set("linkforge:absent:" + customCode, "1", Duration.ofMinutes(1));
        assertFalse(peer.getBean(CodeBloomFilter.class).mightContain(customCode), "code does not exist yet");

        String code = createCustomLink(token, customCode, target);
        awaitPeerBloom(code);
        assertLocation(target, peerGet(code, null));
        assertEquals(200, postJson("/api/links/" + code + "/disable", "{}", token).getStatusCode().value());
        assertEquals(404, peerGet(code, null).statusCode());
    }

    @Test
    void concurrentCreatesAcrossInstancesReturnOneCommittedResult() throws Exception {
        String token = registerForToken();
        String key = "two-instance-create";
        String json = "{\"originalUrl\":\"https://example.com/two-instance-create\"}";
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return postJsonWithHeader("/api/links", json, token, "Idempotency-Key", key);
            });
            var second = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                // The peer already uses a different Redis namespace for create keys.
                var request = HttpRequest.newBuilder(URI.create(peerUrl + "/api/links"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", key)
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build();
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            var a = first.get(20, TimeUnit.SECONDS);
            var b = second.get(20, TimeUnit.SECONDS);
            assertEquals(200, a.getStatusCode().value(), a.getBody());
            assertEquals(200, b.statusCode(), b.body());
            assertEquals(body(a).path("data"), om.readTree(b.body()).path("data"));
            assertEquals(1, body(get("/api/links?page=1&size=100", token)).path("data").path("total").asInt());
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void lateBackfillAndInFlightReadCannotChooseLocationForANewRequest() throws Exception {
        String token = registerForToken();
        String oldTarget = "https://example.com/old";
        String newTarget = "https://example.com/current";
        String code = createLink(token, oldTarget);
        awaitPeerBloom(code);
        assertLocation(oldTarget, peerGet(code, null));
        var loaded = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            ShortLink snapshot = (ShortLink) call.callRealMethod();
            loaded.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS));
            return snapshot;
        }).when(rowLoader).load(code);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var inFlight = worker.submit(() -> get("/r/" + code, null));
            assertTrue(loaded.await(20, TimeUnit.SECONDS));
            var published = patchJson("/api/links/" + code,
                    "{\"originalUrl\":\"" + newTarget + "\"}", token);
            assertEquals(200, published.getStatusCode().value(), published.getBody());
            assertLocation(newTarget, peerGet(code, null));

            release.countDown();
            var prior = inFlight.get(20, TimeUnit.SECONDS);
            assertEquals(302, prior.getStatusCode().value());
            assertEquals(oldTarget, prior.getHeaders().getLocation().toString());
            // Reproduce a stale Redis + local backfill after the new version was served.
            redis.opsForValue().set("linkforge:code:" + code, oldTarget, Duration.ofMinutes(1));
            peer.getBean(UrlLocalCache.class).put(code, oldTarget);
            assertLocation(newTarget, peerGet(code, null));
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void peerRejectsOldPasswordAndOldCookieAfterChange() throws Exception {
        String token = registerForToken();
        var created = postJson("/api/links", """
                {"originalUrl":"https://example.com/protected","accessPassword":"password-old"}
                """, token);
        assertEquals(200, created.getStatusCode().value(), created.getBody());
        String code = body(created).path("data").path("code").asText();
        awaitPeerBloom(code);
        String staleCookie = unlockCookie(code, "password-old");
        assertLocation("https://example.com/protected", peerGet(code, staleCookie));
        assertEquals(200, patchJson("/api/links/" + code,
                "{\"accessPassword\":\"password-new\"}", token).getStatusCode().value());
        var locked = peerGet(code, staleCookie);
        assertEquals(200, locked.statusCode());
        assertTrue(locked.headers().firstValue("Location").isEmpty());
        assertEquals(401, unlock(code, "password-old").statusCode());
        assertLocation("https://example.com/protected", peerGet(code, unlockCookie(code, "password-new")));
    }

    @Test
    void peerUsesPublishedVariantAndChecksItsFinalTarget() throws Exception {
        String token = registerForToken();
        var created = postJson("/api/links", """
                {"originalUrl":"https://example.com/base","variants":[
                   {"key":"A","url":"https://example.com/first","weight":1}]}
                """, token);
        assertEquals(200, created.getStatusCode().value());
        String code = body(created).path("data").path("code").asText();
        awaitPeerBloom(code);
        assertLocation("https://example.com/first", peerGet(code, null));
        var edited = patchJson("/api/links/" + code, """
                {"expectedVersion":1,"variants":[
                   {"key":"A","url":"https://example.com/second","weight":1}]}
                """, token);
        assertEquals(200, edited.getStatusCode().value(), edited.getBody());
        assertLocation("https://example.com/second", peerGet(code, null));
        assertEquals(200, patchJson("/api/links/" + code, """
                {"expectedVersion":2,"variants":[
                   {"key":"A","url":"https://blocked.example.com/third","weight":1}]}
                """, token).getStatusCode().value());
        var blocked = peerGet(code, null);
        assertEquals(403, blocked.statusCode());
        assertTrue(blocked.headers().firstValue("Location").isEmpty());
    }

    private HttpResponse<String> peerGet(String code, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(peerUrl + "/r/" + code)).timeout(Duration.ofSeconds(10));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> unlock(String code, String password) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(peerUrl + "/r/" + code + "/unlock"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("password=" + password)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String unlockCookie(String code, String password) throws Exception {
        var response = unlock(code, password);
        assertEquals(303, response.statusCode(), response.body());
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private void awaitPeerBloom(String code) {
        CodeBloomFilter peerBloom = peer.getBean(CodeBloomFilter.class);
        await().atMost(Duration.ofSeconds(10)).until(() -> peerBloom.mightContain(code));
    }

    private void assertLocation(String expected, HttpResponse<?> response) {
        assertEquals(302, response.statusCode());
        assertEquals(expected, response.headers().firstValue("Location").orElseThrow());
    }
}
