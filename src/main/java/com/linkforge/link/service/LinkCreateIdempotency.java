package com.linkforge.link.service;

import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.security.AuthUser;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class LinkCreateIdempotency {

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
}
