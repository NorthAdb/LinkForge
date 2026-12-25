package com.linkforge.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.time.ZoneId;
import java.util.List;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "linkforge")
public class LinkForgeProperties {

    @Valid
    private Jwt jwt = new Jwt();
    private Auth auth = new Auth();
    /** C1 wave B: origin scanners see in QR/share material; trailing slash trimmed on use. */
    private String publicBaseUrl = "http://localhost:8080";
    /** Unified business timezone for calendar-day quotas and date-windowed reports. */
    private String timezone = "Asia/Shanghai";

    public ZoneId resolvedZoneId() {
        String tz = timezone == null ? "" : timezone.trim();
        return ZoneId.of(tz.isEmpty() ? "Asia/Shanghai" : tz);
    }
    private Qr qr = new Qr();
    private ShortLink shortLink = new ShortLink();
    private Mq mq = new Mq();
    private Bootstrap bootstrap = new Bootstrap();
    private RateLimit rateLimit = new RateLimit();
    private Bloom bloom = new Bloom();
    /** C2 wave A (D-C2-3..8): Redis pub/sub cache bus — Bloom put broadcast now, L1 invalidate in wave C; false = silent no-op. */
    private boolean cacheBusEnabled = true;
    private SingleFlight singleFlight = new SingleFlight();
    private L1 l1 = new L1();
    private ApiKey apiKey = new ApiKey();
    private Webhook webhook = new Webhook();
    private ClickFilter clickFilter = new ClickFilter();
    private Phishing phishing = new Phishing();
    private MaliciousFeed maliciousFeed = new MaliciousFeed();
    /** Batch 3b: hard cap on rows in one raw-click CSV export (the rest is cut and
     * flagged via the X-Export-Truncated header, never silently dropped). */
    private int clicksExportMaxRows = 100_000;
    private LinkAccess linkAccess = new LinkAccess();
    private Metrics metrics = new Metrics();
    private Retention retention = new Retention();
    private Idempotency idempotency = new Idempotency();
    private Admin admin = new Admin();

    @Data
    public static class Admin {
        /** Dedicated platform ops token for internal admin endpoints; blank fails closed. */
        private String opsToken = "";
    }

    @Data
    public static class Idempotency {
        /**
         * Audit M4: pepper keying the HMAC of the access password inside the
         * create-request fingerprint (fingerprint format {@code create-v2},
         * pepper version segment {@code pv1}). Only the HMAC hex ever enters
         * the fingerprint or Redis — never the plaintext, never a bare hash of
         * a low-entropy password. Rotating the pepper fails pre-rotation
         * fingerprints closed (409 on a same-key retry), it never replays them.
         */
        private String pepper = "linkforge-dev-idempotency-pepper";
    }

    @Data
    public static class Retention {
        /**
         * Delete SENT {@code lf_outbox} and {@code lf_webhook_delivery} rows older than
         * this many days. {@code <= 0} disables the job. PENDING, FAILED, and in-flight
         * rows are never deleted. Outbox {@code sent_at} is compared on the DB clock
         * (the column is written with {@code NOW()}); webhook {@code sent_at} is compared
         * on the JVM clock (the column is written from Java).
         */
        private int sentDays = 7;
        /** @Scheduled reads millis (its placeholder parsing knows no Boot duration style). */
        private long cleanupIntervalMs = 3_600_000L;
        private long cleanupInitialDelayMs = 60_000L;
        private int cleanupBatchSize = 1000;
        /** Cap DELETE batches per tick so one pass cannot pin a scheduler thread. */
        private int cleanupMaxPasses = 10;
    }

    @Data
    public static class Metrics {
        /** B1: bearer token for /actuator/prometheus; empty = the endpoint rejects everyone. */
        private String scrapeToken = "";
        /** BacklogGauges sampling period (DB COUNT queries run off the scrape path). */
        private long backlogSampleIntervalMs = 15000;
    }

    @Data
    public static class LinkAccess {
        /** B3: unlock cookie TTL and the two-tier brute-force windows. */
        private long ttlSeconds = 3600;
        private int unlockIpMax = 5;
        private int unlockCodeMax = 50;
        private int unlockWindowSeconds = 300;
    }

    @Data
    public static class Phishing {
        /** B9: a locally maintained domain blocklist/warnlist + userinfo rule. Honest
         * scope: no reputation service, no content scan, the service is still an open redirect. */
        private boolean enabled = true;
        /** Env values replace the whole list (comma separated); defaults must stay empty so
         * existing IT target domains are untouched. */
        private java.util.List<String> blockDomains = new java.util.ArrayList<>();
        private java.util.List<String> warnDomains = new java.util.ArrayList<>();
        /** Optional file: one domain per line, # comments, "!warn " prefix = warn level;
         * hot-reloaded by mtime. Empty = not loaded. */
        private String blocklistFile = "";
        /** @Scheduled reads millis (its placeholder parsing knows no Boot duration style). */
        private long reloadIntervalMs = 30000;
    }

    @Data
    public static class MaliciousFeed {
        /** Batch 3b: URLhaus host feed -> lf_malicious_host -> TargetPolicy BLOCK set.
         * Default OFF: no external fetch (and no external failure source) unless the
         * operator opts in. Verdicts stay purely local either way (D-Bw345-29 holds:
         * no per-request reputation call). */
        private boolean enabled = false;
        private String url = "https://urlhaus.abuse.ch/downloads/hostfile/";
        /** @Scheduled reads millis (its placeholder parsing knows no Boot duration style). */
        private long intervalMs = 21_600_000L;
        private long initialDelayMs = 60_000L;
    }

    @Data
    public static class Jwt {
        @NotBlank(message = "JWT_SECRET is required")
        private String secret;
        private long expireHours = 1;
    }

    @Data
    public static class Auth {
        /** Batch 2a: refresh-token lifetime; every rotation re-issues a fresh row
         * with this lifetime, so an active session never ages out mid-use. */
        private int refreshExpireDays = 30;
        /** Batch 2b: invitation lifetime. A bearer link that adds a person to a
         * tenant stays short-lived (plan D4): single-use, revocable, 7 days. */
        private int invitationExpireDays = 7;
    }

    @Data
    public static class Qr {
        /** D-C1-1: HMAC key for share links; blank derives deterministically from
         * HMAC-SHA256(jwtSecret, "linkforge:qr-share:v1") — no operator burden. */
        private String shareSecret = "";
        /** Default share-link lifetime; the request body may clamp it to [1..3600]. */
        private int shareTtlSeconds = 300;
    }

    @Data
    public static class ShortLink {
        private long cacheTtlSeconds = 3600;
        /** B-wave1: positive-cache TTL = base + uniform [0, jitter] (upward only). */
        private long cacheTtlJitterSeconds = 300;
        /** B-wave1: negative-cache (confirmed-absent codes) base TTL; <= 0 disables the negative cache. */
        private long absentTtlSeconds = 60;
        private long absentTtlJitterSeconds = 30;
        private int codeLength = 7;
    }

    @Data
    public static class Mq {
        /** When true, click events go through the outbox+relay instead of a hot-path publish. */
        private boolean asyncClickEnabled = false;
        /** D7=A: keep the sync lf_click_log write alongside the outbox path. */
        private boolean syncClickEnabled = true;
        /** A7 relay: drains PENDING outbox rows to RabbitMQ. */
        private boolean relayEnabled = true;
        private int relayBatchSize = 100;
        /** Upper bound on consecutive full batches drained per scheduled tick (clamped >= 1). */
        private int relayMaxBatchesPerTick = 20;
        /** Lease duration (seconds, DB clock) held while a claimed outbox row is PROCESSING. */
        private int relayLeaseSeconds = 60;
        private long relayFixedDelayMs = 2000;
        private long relayInitialDelayMs = 3000;
        /** A7 audit N3: attempts beyond this mark the row FAILED instead of retrying forever. */
        private int relayMaxAttempts = 30;
        /** Lookback window (hours) for ClickLogReconciler so it never full-scans historical lf_click_log rows. */
        private int reconcileLookbackHours = 168;
    }

    @Data
    public static class Bootstrap {
        private boolean enabled = true;
        private String tenantName = "demo";
        private String username = "admin";
        /** Required via LINKFORGE_BOOTSTRAP_PASSWORD. No default in source. */
        private String password;
    }

    @Data
    public static class Bloom {
        /** A9: a negative answer is authoritative (code never created) -> 404 before MySQL. */
        private boolean enabled = true;
        /** Capacity hint; inserting well beyond this degrades the false-positive rate (README). */
        private int expectedInsertions = 100_000;
        /** Desired false-positive probability; false positives just fall through to cache+DB. */
        private double fpp = 0.0001;
        /** C2 wave B (D-C2-9): scheduled full rebuild switch; false = the job returns immediately. */
        private boolean rebuildEnabled = true;
        /** @Scheduled reads millis (its placeholder parsing knows no Boot duration style). */
        private long rebuildIntervalMs = 86_400_000L;
    }

    @Data
    public static class SingleFlight {
        /** A10: merge concurrent same-code hot-path row reads into one in-flight DB read. */
        private boolean enabled = true;
        /** Follower wait cap; on expiry the follower does its own DB read (fail-open). */
        private long waitTimeoutMs = 500;
    }

    @Data
    public static class L1 {
        /** B-wave1 B8: process-local URL cache in front of Redis; a hit never skips the DB row read. */
        private boolean enabled = true;
        private long maximumSize = 10_000;
        /** Must stay well under the Redis positive-cache TTL. */
        private long ttlSeconds = 10;
    }

    @Data
    public static class ApiKey {
        /** B-wave2 B4: quotas fall back to these when the key row stores NULL. */
        private int defaultQuotaPerMinute = 120;
        private int defaultQuotaPerDay = 10_000;
        private int maxActivePerUser = 10;
        /** Bw2-N4: a key creator cannot raise a key above these caps. */
        private int maxQuotaPerMinute = 1_000;
        private int maxQuotaPerDay = 100_000;
    }

    @Data
    public static class Webhook {
        /** B-wave2 B5: click webhooks off the A7 outbox chain. */
        private boolean enabled = true;
        /** Relay drain switch; test contexts default it off so only one relay race-drains the shared table. */
        private boolean relayEnabled = true;
        /** Base64 of a 32-byte AES-256 master key; missing key degrades the feature off. */
        private String secretMasterKey = "";
        private long relayFixedDelayMs = 2000;
        private long relayInitialDelayMs = 5000;
        private int relayBatchSize = 50;
        /** Bounded worker-pool concurrency for delivering a claimed webhook batch. */
        private int relayConcurrency = 8;
        /** Lease duration (seconds, DB clock) held while a claimed delivery row is PROCESSING. */
        private int relayLeaseSeconds = 60;
        private int maxAttempts = 8;
        private long backoffBaseSeconds = 10;
        private long backoffMaxSeconds = 3600;
        private int connectTimeoutMs = 2000;
        private int requestTimeoutMs = 5000;
        /** IT-only escape hatch; must never be true in prod (D-Bw2-15). */
        private boolean allowPrivateTargets = false;
        /** C1 wave C (D-C1-23): hard cap on digest parts per window; overflow sets truncated. */
        private int aggregateMaxParts = 10;
    }

    @Data
    public static class ClickFilter {
        /** B2: prefetch headers and named preview bots get the normal 302 but record no click. */
        private boolean enabled = true;
        private boolean prefetchHeadersEnabled = true;
        /**
         * Lowercase substrings matched against User-Agent; the env value replaces the whole
         * list. Keep out curl/wget/java//okhttp and the generic "bot" — they would swallow
         * ITs, drill scripts and real tooling (D-Bw345-3).
         */
        private List<String> botUaTokens = List.of(
                "slackbot", "slack-imgproxy", "facebookexternalhit", "facebookcatalog", "twitterbot",
                "telegrambot", "whatsapp", "discordbot", "linkedinbot", "skypeuripreview",
                "pinterestbot", "redditbot", "embedly", "iframely", "googlebot", "bingbot",
                "bingpreview", "applebot", "yandexbot", "duckduckbot", "baiduspider");
    }

    @Data
    public static class RateLimit {
        /** Sliding-window-log per-IP limit for open registration (Redis ZSET + Lua, Redis TIME clock). */
        private int registerMax = 5;
        private int registerWindowSeconds = 600;
        /** Sliding-window-log per-IP limit for login attempts (audit H1: login had no limit at all). */
        private int loginMax = 5;
        private int loginWindowSeconds = 600;
        /**
         * Sliding-window-log per-account (tenant + username) limit for login attempts.
         * Second gate beside the per-IP one: rotating source IPs does not reset it, and
         * many users behind one shared egress IP do not share one bucket.
         */
        private int loginAccountMax = 5;
        private int loginAccountWindowSeconds = 600;
        /** Sliding-window-log per-IP limit for the refresh endpoint (same tier as
         * login): the endpoint is public and credential-bearing, so guessing raw
         * refresh tokens must stay expensive even though only hashes are stored. */
        private int refreshMax = 5;
        private int refreshWindowSeconds = 600;
        /** Sliding-window-log per-IP limit for logout (same tier as login). */
        private int logoutMax = 5;
        private int logoutWindowSeconds = 600;
        /** Sliding-window-log per-IP limit for invitation acceptance (same tier
         * as login): the endpoint is public and credential-bearing, so probing
         * invitation tokens must stay expensive even though only hashes are stored. */
        private int acceptInvitationMax = 5;
        private int acceptInvitationWindowSeconds = 600;
        /** Sliding-window-log per-user limit for link creation. */
        private int createMax = 30;
        private int createWindowSeconds = 60;
        /** D-C3-22: per-user limit for POST /api/links/import — one token per request, never per row. */
        private int importMax = 5;
        private int importWindowSeconds = 60;
        /** Sliding-window-log per-IP limit for public redirects. */
        private int redirectMax = 300;
        private int redirectWindowSeconds = 60;
        /** TTL of the Idempotency-Key -> code mapping. */
        private long idempotencyTtlSeconds = 86400;
        /** Honor X-Forwarded-For only behind a trusted reverse proxy; spoofable otherwise. */
        private boolean trustXff = false;
        private String keyPrefix = "linkforge:rl:";
    }
}
