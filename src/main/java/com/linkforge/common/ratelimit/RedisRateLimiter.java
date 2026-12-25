package com.linkforge.common.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Sliding window log over a Redis ZSET (Lua, clocked by Redis TIME) — not a fixed
 * window and not a token bucket. Only allowed requests enter the window, so rejected
 * callers cannot prolong their own lockout, and a full window reports a real
 * Retry-After (the oldest live entry). Redis errors degrade open (allowed); every
 * fail-open is counted so a silently disabled limiter stays visible.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisRateLimiter {

    private static final DefaultRedisScript<List> SLIDING_WINDOW_SCRIPT =
            loadScript("/redis/sliding_window.lua", List.class);
    private static final DefaultRedisScript<Long> FIXED_WINDOW_SCRIPT =
            loadScript("/redis/fixed_window.lua", Long.class);

    // Load each script text ONCE at class init through this class's own classloader.
    // setLocation() instead defers the resource read to the first acquire()
    // on an arbitrary request thread, whose context classloader may belong
    // to an already-stopped web application instance (observed in the IT
    // suite once enough Spring contexts had been created and evicted:
    // "Illegal access: this web application instance has been stopped
    // already. Could not load [redis/sliding_window.lua]") — every acquire
    // then threw, degraded open, and rate limiting silently switched off.
    // With the text embedded, no runtime resource access ever happens, and
    // a missing script fails class initialization instead of failing open.
    private static <T> DefaultRedisScript<T> loadScript(String resourcePath, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        try (InputStream in = RedisRateLimiter.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException(resourcePath + " not found on the classpath");
            }
            script.setScriptText(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new IllegalStateException("could not load " + resourcePath, ex);
        }
        script.setResultType(resultType);
        return script;
    }

    private final StringRedisTemplate stringRedisTemplate;
    private final MeterRegistry meterRegistry;

    /** Sliding window verdict; use this when the caller wants a Retry-After. */
    @SuppressWarnings("unchecked")
    public RateLimitDecision acquire(String key, int max, int windowSeconds) {
        if (max <= 0) {
            return new RateLimitDecision(false, windowSeconds, 0);
        }
        List<Long> result;
        try {
            result = stringRedisTemplate.execute(SLIDING_WINDOW_SCRIPT, List.of(key),
                    String.valueOf(max), String.valueOf(windowSeconds * 1000L),
                    String.valueOf(ThreadLocalRandom.current().nextLong()));
        } catch (Exception ex) {
            return failOpen(key, "error", ex);
        }
        if (result == null || result.size() < 3 || result.get(0) == null) {
            return failOpen(key, "null", null);
        }
        boolean allowed = result.get(0) == 1L;
        long retryMs = Math.max(1L, result.get(2));
        int retryAfter = (int) Math.min(windowSeconds, (retryMs + 999) / 1000);
        return new RateLimitDecision(allowed, retryAfter, result.get(1));
    }

    /** Boolean convenience over {@link #acquire}. */
    public boolean tryAcquire(String key, int max, int windowSeconds) {
        return acquire(key, max, windowSeconds).allowed();
    }

    /**
     * Atomic fixed-window counter (Lua INCR + EXPIRE with TTL == -1 self-heal),
     * kept for counters whose semantics are a calendar reset — the API key daily
     * quota (configured via {@code linkforge.timezone}). Degrades open on Redis
     * errors and records the same {@code linkforge.ratelimit.failopen} metric as
     * the sliding-window path.
     */
    public boolean tryAcquireFixedWindow(String key, int max, int windowSeconds) {
        if (max <= 0) {
            return false;
        }
        Long count;
        try {
            count = stringRedisTemplate.execute(FIXED_WINDOW_SCRIPT, List.of(key),
                    String.valueOf(windowSeconds));
        } catch (RuntimeException ex) {
            return failOpen(key, "error", ex).allowed();
        }
        if (count == null) {
            return failOpen(key, "null", null).allowed();
        }
        return count <= max;
    }

    private RateLimitDecision failOpen(String key, String reason, Exception ex) {
        if (ex != null) {
            log.warn("rate limiter degraded open for {}: {}", key, ex.getMessage());
        }
        meterRegistry.counter("linkforge.ratelimit.failopen", "reason", reason).increment();
        return new RateLimitDecision(true, 0, 0);
    }
}
