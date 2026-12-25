package com.linkforge.link.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.link.dto.CreateShortLinkRequest;
import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.link.dto.VariantSpec;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.link.support.LinkTags;
import com.linkforge.security.AuthUser;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
class LinkCreateIdempotency {

    private static final String DEFAULT_PEPPER = "linkforge-dev-idempotency-pepper";

    record Result(String fingerprint, CreateShortLinkResponse response) {}

    private static final String SELECT_ACTIVE = """
            SELECT request_fingerprint, link_id, code, original_url
            FROM lf_link_create_idempotency
            WHERE tenant_id = ? AND user_id = ? AND key_hash = UNHEX(?)
              AND expires_at > UTC_TIMESTAMP(6)
            """;

    private final JdbcTemplate jdbc;

    Result find(AuthUser user, String keyHash) {
        return read(SELECT_ACTIVE, user, keyHash);
    }

    /** Reserve the key inside the create transaction. A concurrent caller waits for its owner. */
    Result lock(AuthUser user, String keyHash) {
        jdbc.update("""
                INSERT INTO lf_link_create_idempotency (tenant_id, user_id, key_hash)
                VALUES (?, ?, UNHEX(?))
                ON DUPLICATE KEY UPDATE user_id = user_id
                """, user.getTenantId(), user.getUserId(), keyHash);
        return read(SELECT_ACTIVE + " FOR UPDATE", user, keyHash);
    }

    void complete(AuthUser user, String keyHash, String fingerprint,
                  CreateShortLinkResponse response, long ttlSeconds) {
        jdbc.update("""
                UPDATE lf_link_create_idempotency
                SET request_fingerprint = ?, link_id = ?, code = ?, original_url = ?,
                    expires_at = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                WHERE tenant_id = ? AND user_id = ? AND key_hash = UNHEX(?)
                """, fingerprint, response.getId(), response.getCode(), response.getOriginalUrl(), ttlSeconds,
                user.getTenantId(), user.getUserId(), keyHash);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void purgeExpired() {
        jdbc.update("""
                DELETE FROM lf_link_create_idempotency
                WHERE expires_at <= UTC_TIMESTAMP(6)
                ORDER BY expires_at LIMIT 1000
                """);
    }

    private Result read(String sql, AuthUser user, String keyHash) {
        return jdbc.query(sql, (rs, row) -> {
            String code = rs.getString("code");
            var response = new CreateShortLinkResponse(rs.getLong("link_id"), code,
                    rs.getString("original_url"), "/r/" + code);
            return new Result(rs.getString("request_fingerprint"), response);
        }, user.getTenantId(), user.getUserId(), keyHash).stream().findFirst().orElse(null);
    }

    static BizException idempotencyReused() {
        return new BizException(409, "IDEMPOTENCY_KEY_REUSED: this Idempotency-Key "
                + "was already used with a different request body");
    }

    /** The password counts as set exactly when storage would commit one. */
    static boolean hasAccessPassword(CreateShortLinkRequest request) {
        return request.getAccessPassword() != null && !request.getAccessPassword().isBlank();
    }

    /**
     * Audit fix M4: stable fingerprint of a create request, format {@code create-v2}
     * with pepper version {@code pv1}. The password contributes its HMAC-SHA256 of
     * the trimmed stored form under the configured pepper.
     */
    static String fingerprint(CreateShortLinkRequest request, String configuredPepper) {
        StringBuilder sb = new StringBuilder("create-v2");
        appendField(sb, "pepperVersion", "pv1");
        appendCanonicalCreateFields(sb, request);
        appendField(sb, "accessPasswordHmac",
                hasAccessPassword(request) ? passwordHmacHex(request.getAccessPassword(), configuredPepper) : null);
        appendVariantFields(sb, request);
        return sha256Hex(sb.toString());
    }

    /** Batch-3b {@code create-v1} fingerprint kept for verifying settled Redis {@code v2:} entries. */
    static String legacyFingerprint(CreateShortLinkRequest request) {
        StringBuilder sb = new StringBuilder("create-v1");
        appendCanonicalCreateFields(sb, request);
        appendField(sb, "accessPasswordSet", hasAccessPassword(request) ? "1" : "0");
        appendVariantFields(sb, request);
        return sha256Hex(sb.toString());
    }

    static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void appendCanonicalCreateFields(StringBuilder sb, CreateShortLinkRequest request) {
        appendField(sb, "originalUrl", request.getOriginalUrl());
        appendField(sb, "customCode", request.getCustomCode());
        appendField(sb, "expireAt", request.getExpireAt() == null ? null : request.getExpireAt().toString());
        appendField(sb, "title", request.getTitle());
        appendField(sb, "utmSource", request.getUtmSource());
        appendField(sb, "utmMedium", request.getUtmMedium());
        appendField(sb, "utmCampaign", request.getUtmCampaign());
        appendField(sb, "utmTerm", request.getUtmTerm());
        appendField(sb, "utmContent", request.getUtmContent());
        appendField(sb, "tags", LinkTags.normalize(request.getTags()));
    }

    private static void appendVariantFields(StringBuilder sb, CreateShortLinkRequest request) {
        if (request.getVariants() != null) {
            List<VariantSpec> sorted = new ArrayList<>(request.getVariants());
            sorted.sort(Comparator.comparing(VariantSpec::getKey,
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            for (VariantSpec spec : sorted) {
                appendField(sb, "variant.key", spec.getKey());
                appendField(sb, "variant.url", spec.getUrl());
                appendField(sb, "variant.weight", spec.getWeight() == null ? null : spec.getWeight().toString());
                appendField(sb, "variant.matchRule", spec.getMatchRule());
            }
        }
    }

    private static String passwordHmacHex(String accessPassword, String configuredPepper) {
        String pepper = (configuredPepper == null || configuredPepper.isBlank()) ? DEFAULT_PEPPER : configuredPepper;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                    mac.doFinal(accessPassword.trim().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    /**
     * Reads a pre-upgrade Redis idempotency entry while its 24h TTL has not expired.
     * Supports plain codes, batch-3b {@code v2:}, and audit M4 {@code v3:} values.
     */
    static CreateShortLinkResponse replayLegacyCreate(StringRedisTemplate stringRedisTemplate,
                                                      ShortLinkMapper shortLinkMapper,
                                                      MeterRegistry meterRegistry,
                                                      String idemKey, AuthUser user,
                                                      CreateShortLinkRequest request, String fingerprint) {
        String settled;
        try {
            settled = stringRedisTemplate.opsForValue().get(idemKey);
        } catch (Exception ex) {
            log.warn("legacy create idempotency lookup failed for user {}", user.getUserId());
            meterRegistry.counter("linkforge.cache.failopen", "op", "idem_get").increment();
            return null;
        }
        if (settled == null || settled.isBlank()) {
            return null;
        }
        if ("pending".equals(settled)) {
            throw new BizException(503, "idempotent create still in progress, retry later");
        }
        boolean passwordRequest = hasAccessPassword(request);
        String code = settled;
        if (settled.startsWith("v3:")) {
            int split = settled.indexOf(':', 3);
            if (split > 3) {
                String storedFingerprint = settled.substring(3, split);
                code = settled.substring(split + 1);
                if (!storedFingerprint.equals(fingerprint)) {
                    throw idempotencyReused();
                }
            }
        } else if (settled.startsWith("v2:")) {
            int split = settled.indexOf(':', 3);
            if (split > 3) {
                String storedFingerprint = settled.substring(3, split);
                code = settled.substring(split + 1);
                if (passwordRequest || !storedFingerprint.equals(legacyFingerprint(request))) {
                    throw idempotencyReused();
                }
            }
        } else if (passwordRequest) {
            throw idempotencyReused();
        }
        ShortLink link = shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
        if (link == null || link.getCreatedBy() == null || !link.getCreatedBy().equals(user.getUserId())) {
            return null;
        }
        return new CreateShortLinkResponse(link.getId(), link.getCode(), link.getOriginalUrl(),
                "/r/" + link.getCode());
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        sb.append('\n').append(name).append('=');
        if (value == null) {
            sb.append("-1:");
        } else {
            sb.append(value.length()).append(':').append(value);
        }
    }
}
