package com.linkforge.link.service;

import com.linkforge.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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
    @SpyBean
    private ShortLinkService links;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @EnabledIfSystemProperty(named = "linkforge.verify-t05", matches = "true",
            disabledReason = "T05 implements edit/disable concurrency; opt in to reproduce the failing regression")
    void titleEditPreservesConcurrentDisable() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/three");
        var before = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var pauseFirst = new AtomicBoolean(true);
        doAnswer(call -> {
            Object row = call.callRealMethod();
            if (pauseFirst.getAndSet(false)) {
                before.countDown();
                assertTrue(resume.await(20, TimeUnit.SECONDS), "release the paused title request");
            }
            return row;
        }).when(links).getOwnedLink(code);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var late = worker.submit(() -> patchJson("/api/links/" + code, "{\"title\":\"updated\"}", token));
            assertTrue(before.await(20, TimeUnit.SECONDS), "title request reached its database read");
            var disabled = postJson("/api/links/" + code + "/disable", "{}", token);
            assertEquals(200, disabled.getStatusCode().value());
            assertEquals(0, status(code), "disable response precedes the late PATCH");
            resume.countDown();
            assertEquals(200, late.get(20, TimeUnit.SECONDS).getStatusCode().value());
            assertEquals(0, status(code), "the late title edit must preserve the disabled state");
            assertEquals("updated", jdbc.queryForObject("SELECT title FROM lf_short_link WHERE code = ?", String.class, code));
            assertEquals(404, get("/r/" + code, null).getStatusCode().value());
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    private int status(String code) {
        return jdbc.queryForObject("SELECT status FROM lf_short_link WHERE code = ?", Integer.class, code);
    }
}
