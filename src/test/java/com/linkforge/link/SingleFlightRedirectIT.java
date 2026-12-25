package com.linkforge.link;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.service.LinkVersionHistory;
import com.linkforge.link.support.ShortLinkRowLoader;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;

/** A fresh row read per request, with singleflight only for an immutable version. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.rate-limit.key-prefix=linkforge:rl:it-sf:",
        "linkforge.rate-limit.register-max=1000",
        "linkforge.rate-limit.create-max=200",
        "linkforge.rate-limit.redirect-max=1000",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@ActiveProfiles("test")
class SingleFlightRedirectIT extends AbstractIntegrationTest {

    @SpyBean
    private ShortLinkRowLoader rowLoader;

    @SpyBean
    private LinkVersionHistory history;

    @Autowired
    private LinkForgeProperties properties;

    @Autowired
    private MeterRegistry meterRegistry;

    private final AtomicLong snapshotReads = new AtomicLong();

    @BeforeEach
    void resetSpyAndCounter() {
        Mockito.reset(history, rowLoader);
        snapshotReads.set(0);
    }

    private void spySnapshotReads(int delayMs) {
        doAnswer(inv -> {
            snapshotReads.incrementAndGet();
            if (delayMs > 0) {
                Thread.sleep(delayMs);
            }
            return inv.callRealMethod();
        }).when(history).routingSnapshot(any());
    }

    private double counter(String name) {
        var c = meterRegistry.find(name).counter();
        return c == null ? 0.0 : c.count();
    }

    @Test
    void concurrentRedirectsShareOneSnapshotAfterIndependentStateReads() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/sf-burst");
        spySnapshotReads(300);

        int n = 24;
        double loads0 = counter("linkforge.singleflight.loads");
        double shared0 = counter("linkforge.singleflight.shared");
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return get("/r/" + code, null).getStatusCode().value();
                }));
            }
            go.countDown();
            for (Future<Integer> f : futures) {
                assertEquals(302, f.get(15, TimeUnit.SECONDS), "every rider must land on the real URL");
            }
        } finally {
            pool.shutdownNow();
        }
        verify(rowLoader, times(n)).load(code);
        assertEquals(1, snapshotReads.get(), "the burst shares one immutable snapshot");
        assertEquals(1.0, counter("linkforge.singleflight.loads") - loads0, "loads must grow by one lead");
        assertEquals(n - 1.0, counter("linkforge.singleflight.shared") - shared0, "every other rider must share");
    }

    @Test
    void mergeDisabledEveryRequestReadsItsOwnSnapshot() throws Exception {
        properties.getSingleFlight().setEnabled(false);
        properties.getL1().setEnabled(false);
        try {
            String token = registerForToken();
            String code = createLink(token, "https://example.com/sf-off");
            spySnapshotReads(0);

            int n = 12;
            double loads0 = counter("linkforge.singleflight.loads");
            ExecutorService pool = Executors.newFixedThreadPool(n);
            try {
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    futures.add(pool.submit(() -> {
                        go.await();
                        return get("/r/" + code, null).getStatusCode().value();
                    }));
                }
                go.countDown();
                for (Future<Integer> f : futures) {
                    assertEquals(302, f.get(15, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(n, snapshotReads.get(), "disabled merger must read per request");
            assertEquals(0.0, counter("linkforge.singleflight.loads") - loads0,
                    "disabled merger must not count leads");
        } finally {
            properties.getL1().setEnabled(true);
            properties.getSingleFlight().setEnabled(true);
        }
    }

    @Test
    void warmRedirectsHitImmutableSnapshotL1AndUnknownCodesSkipMysql() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/sf-warm");
        spySnapshotReads(0);

        String missing = unique("no-db");
        assertEquals(404, get("/r/" + missing, null).getStatusCode().value());
        verify(rowLoader, never()).load(missing);

        double hit0 = meterRegistry.find("linkforge.snapshot.l1").tag("result", "hit").counter() == null
                ? 0.0 : meterRegistry.find("linkforge.snapshot.l1").tag("result", "hit").counter().count();
        assertEquals(302, get("/r/" + code, null).getStatusCode().value());
        assertEquals(1, snapshotReads.get(), "cold v1 redirect loads immutable snapshot once");

        for (int i = 0; i < 8; i++) {
            assertEquals(302, get("/r/" + code, null).getStatusCode().value());
        }
        assertEquals(1, snapshotReads.get(), "warm v1 redirects must serve snapshot from L1 with zero DB reads");
        double hitAfterV1 = meterRegistry.find("linkforge.snapshot.l1").tag("result", "hit").counter().count();
        assertEquals(8.0, hitAfterV1 - hit0, "every warm redirect hits the immutable snapshot L1");

        var patched = patchJson("/api/links/" + code,
                "{\"expectedVersion\":1,\"originalUrl\":\"https://example.com/sf-warm-v2\"}", token);
        assertEquals(200, patched.getStatusCode().value(), patched.getBody());

        assertEquals(302, get("/r/" + code, null).getStatusCode().value());
        assertEquals(2, snapshotReads.get(), "bumped v2 misses L1 once and loads the new immutable snapshot");
        for (int i = 0; i < 4; i++) {
            assertEquals(302, get("/r/" + code, null).getStatusCode().value());
        }
        assertEquals(2, snapshotReads.get(), "warm v2 redirects hit L1 with zero extra DB reads");
    }

    @Test
    void disableDuringInFlightReadIsNotRiddenByLaterRequests() throws Exception {
        String token = registerForToken();
        String code = createLink(token, "https://example.com/sf-forget");
        spySnapshotReads(300);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> slow = pool.submit(() -> get("/r/" + code, null).getStatusCode().value());
            await().atMost(java.time.Duration.ofSeconds(5)).until(() -> snapshotReads.get() >= 1);

            assertEquals(200, postJson("/api/links/" + code + "/disable", "{}", token).getStatusCode().value());
            // The new request sees the committed disabled row and skips the old version flight.
            assertEquals(404, get("/r/" + code, null).getStatusCode().value(),
                    "a request after disable must not ride the pre-disable in-flight read");
            assertEquals(302, slow.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
