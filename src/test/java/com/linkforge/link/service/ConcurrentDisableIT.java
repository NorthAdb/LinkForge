package com.linkforge.link.service;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.link.dto.UpdateShortLinkRequest;
import com.linkforge.security.AuthUser;
import com.linkforge.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ConcurrentDisableIT extends AbstractIntegrationTest {
    @Autowired
    private ShortLinkService links;
    @SpyBean
    private ShortLinkCrudService crudService;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void titleEditPreservesConcurrentDisable() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/three");
        var before = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        pauseAfterOwnedRead(code, before, resume);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var late = worker.submit(() -> patchJson("/api/links/" + code, "{\"title\":\"updated\"}", token));
            assertTrue(before.await(20, TimeUnit.SECONDS), "title request reached its database read");
            var disabled = postJson("/api/links/" + code + "/disable", "{}", token);
            assertEquals(200, disabled.getStatusCode().value());
            assertEquals(0, status(code), "disable response precedes the late PATCH");
            resume.countDown();
            var response = late.get(20, TimeUnit.SECONDS);
            assertEquals(200, response.getStatusCode().value(), response.getBody());
            assertEquals(0, body(response).path("data").path("status").asInt(-1));
            assertEquals(3, body(response).path("data").path("version").asLong(-1));
            assertEquals(0, status(code), "the late title edit must preserve the disabled state");
            assertEquals("updated", jdbc.queryForObject("SELECT title FROM lf_short_link WHERE code = ?", String.class, code));
            assertEquals(404, get("/r/" + code, null).getStatusCode().value());
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void serviceTransactionsMergeAnOlderTitleEditWithTheNewTarget() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/old");
        var owner = jdbc.queryForObject("""
                SELECT created_by, tenant_id FROM lf_short_link WHERE code=?
                """, (rs, row) -> new AuthUser(rs.getLong("created_by"), rs.getLong("tenant_id"), "owner", null), code);
        var before = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        pauseAfterOwnedRead(code, before, resume);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var title = new UpdateShortLinkRequest();
            title.setTitle("merged title");
            var late = worker.submit(() -> {
                UserContext.set(owner);
                try {
                    return links.update(code, title);
                } finally {
                    UserContext.clear();
                }
            });
            assertTrue(before.await(20, TimeUnit.SECONDS));
            var target = new UpdateShortLinkRequest();
            target.setOriginalUrl("https://example.com/new");
            UserContext.set(owner);
            assertEquals(2L, links.update(code, target).getVersion());
            resume.countDown();
            var merged = late.get(20, TimeUnit.SECONDS);
            assertEquals(3L, merged.getVersion());
            assertEquals("merged title", merged.getTitle());
            assertEquals("https://example.com/new", merged.getOriginalUrl());
        } finally {
            UserContext.clear();
            resume.countDown();
            worker.shutdownNow();
        }
    }

    private void pauseAfterOwnedRead(String code, CountDownLatch before, CountDownLatch resume) {
        var pauseFirst = new AtomicBoolean(true);
        doAnswer(call -> {
            Object row = call.callRealMethod();
            if (pauseFirst.getAndSet(false)) {
                before.countDown();
                assertTrue(resume.await(20, TimeUnit.SECONDS), "release the paused title request");
            }
            return row;
        }).when(crudService).getOwnedLink(code);
    }

    @Test
    void rulesConflictReturnsCurrentVersionAndKeepsLegacyClientContract() throws Exception {
        String owner = registerForToken();
        String otherTenant = registerForToken();
        String code = createLink(owner, "https://example.com/base");
        String path = "/api/links/" + code;
        long version = body(get(path, owner)).path("data").path("version").asLong(-1);
        assertEquals(1, version);
        assertEquals(200, postJson(path + "/disable", "{}", owner).getStatusCode().value());

        String stale = """
                {"expectedVersion":%d,"variants":[{"key":"A","url":"https://example.com/a","weight":1}]}
                """.formatted(version);
        assertEquals(404, patchJson(path, stale, otherTenant).getStatusCode().value());
        var conflict = patchJson(path, stale, owner);
        assertEquals(409, conflict.getStatusCode().value(), conflict.getBody());
        assertEquals(2, body(conflict).path("data").path("currentVersion").asLong(-1));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM lf_link_variant WHERE link_id=(SELECT id FROM lf_short_link WHERE code=?)
                """, Integer.class, code));

        var legacy = patchJson(path, """
                {"variants":[{"key":"A","url":"https://example.com/a","weight":1}]}
                """, owner);
        assertEquals(200, legacy.getStatusCode().value(), legacy.getBody());
        assertEquals(3, body(legacy).path("data").path("version").asLong(-1));
        assertEquals("A", body(legacy).path("data").path("variants").get(0).path("key").asText());
        assertEquals(404, get("/r/" + code, null).getStatusCode().value());
    }

    private int status(String code) {
        return jdbc.queryForObject("SELECT status FROM lf_short_link WHERE code = ?", Integer.class, code);
    }
}
