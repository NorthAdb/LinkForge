package com.linkforge.user;

import com.linkforge.AbstractIntegrationTest;
import com.linkforge.auth.SessionService;
import com.linkforge.common.exception.BizException;
import com.linkforge.user.dto.LoginRequest;
import com.linkforge.user.entity.UserAccount;
import com.linkforge.user.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * P2-B #8b integration tests: proves the BCrypt-to-session TOCTOU window is closed
 * against real MySQL without holding a DB row lock across BCrypt.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "linkforge.rate-limit.key-prefix=linkforge:rl:it-login-toctou:",
        "linkforge.rate-limit.register-max=1000",
        "linkforge.rate-limit.login-max=1000",
        "linkforge.rate-limit.login-account-max=1000"
})
@ActiveProfiles("test")
class LoginToctouIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "it-pass-123456";

    @Autowired
    private AuthService authService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private record Registered(String tenantName, String username, long userId) {
    }

    private Registered registerUser() throws Exception {
        String tenant = unique("toctou");
        String username = unique("u");
        ResponseEntity<String> resp = postJson("/api/auth/register", om.writeValueAsString(Map.of(
                "tenantName", tenant, "username", username, "password", PASSWORD)), null);
        assertEquals(200, resp.getStatusCode().value(), resp.getBody());
        long userId = body(resp).path("data").path("userId").asLong();
        return new Registered(tenant, username, userId);
    }

    private long liveRefreshCount(long userId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lf_refresh_token WHERE user_id = ? AND revoked_at IS NULL",
                Long.class, userId);
        return count == null ? -1 : count;
    }

    private static MockHttpServletRequest mockHttpRequest() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        return req;
    }

    @Test
    void logoutAllBetweenPasswordCheckAndStartSessionRejectsAndMintsZeroTokens() throws Exception {
        Registered reg = registerUser();
        LoginRequest req = new LoginRequest();
        req.setTenantName(reg.tenantName());
        req.setUsername(reg.username());
        req.setPassword(PASSWORD);

        // Step 1: BCrypt succeeds and captures pre-change token_version + password_hash
        UserAccount verified = authService.login(req, mockHttpRequest());
        int expectedVersion = verified.getTokenVersion() == null ? 0 : verified.getTokenVersion();

        // Step 2: Concurrent logout-all happens before startSession acquires FOR UPDATE
        sessionService.logoutAll(reg.userId());
        assertEquals(0, liveRefreshCount(reg.userId()));

        // Step 3: startSession must abort with 401 and leave zero live refresh tokens
        BizException ex = assertThrows(BizException.class, () -> sessionService.startSession(
                verified.getId(), expectedVersion, verified.getPasswordHash(), mockHttpRequest()));
        assertEquals(401, ex.getCode());
        assertEquals(0, liveRefreshCount(reg.userId()),
                "aborted login must not mint any refresh token");
    }

    @Test
    void changePasswordBetweenPasswordCheckAndStartSessionRejectsAndMintsZeroTokens() throws Exception {
        Registered reg = registerUser();
        LoginRequest req = new LoginRequest();
        req.setTenantName(reg.tenantName());
        req.setUsername(reg.username());
        req.setPassword(PASSWORD);

        UserAccount verified = authService.login(req, mockHttpRequest());
        int expectedVersion = verified.getTokenVersion() == null ? 0 : verified.getTokenVersion();

        // Concurrent password change replaces password_hash and bumps token_version
        sessionService.changePassword(reg.userId(), PASSWORD, "new-pass-987654");
        assertEquals(0, liveRefreshCount(reg.userId()));

        BizException ex = assertThrows(BizException.class, () -> sessionService.startSession(
                verified.getId(), expectedVersion, verified.getPasswordHash(), mockHttpRequest()));
        assertEquals(401, ex.getCode());
        assertEquals(0, liveRefreshCount(reg.userId()),
                "aborted login must not mint any refresh token after password change");
    }

    @Test
    void passwordHashDriftWithoutVersionBumpStillRejectsLogin() throws Exception {
        Registered reg = registerUser();
        // Clear registration's refresh token so live count starts at 0
        jdbcTemplate.update("DELETE FROM lf_refresh_token WHERE user_id = ?", reg.userId());

        LoginRequest req = new LoginRequest();
        req.setTenantName(reg.tenantName());
        req.setUsername(reg.username());
        req.setPassword(PASSWORD);

        UserAccount verified = authService.login(req, mockHttpRequest());
        int expectedVersion = verified.getTokenVersion() == null ? 0 : verified.getTokenVersion();

        // Mutate password_hash in place without bumping token_version
        jdbcTemplate.update("UPDATE lf_user SET password_hash = ? WHERE id = ?",
                "$2a$10$changedHashValueDuringBcryptWindow000000000000000000000", reg.userId());

        BizException ex = assertThrows(BizException.class, () -> sessionService.startSession(
                verified.getId(), expectedVersion, verified.getPasswordHash(), mockHttpRequest()));
        assertEquals(401, ex.getCode());
        assertEquals(0, liveRefreshCount(reg.userId()));
    }

    @Test
    void normalLoginStillSucceedsEndToEnd() throws Exception {
        Registered reg = registerUser();
        ResponseEntity<String> resp = postJson("/api/auth/login", om.writeValueAsString(Map.of(
                "tenantName", reg.tenantName(), "username", reg.username(), "password", PASSWORD)), null);
        assertEquals(200, resp.getStatusCode().value(), resp.getBody());
        var data = body(resp).path("data");
        assertFalse(data.path("token").asText().isBlank());
        assertFalse(data.path("refreshToken").asText().isBlank());
    }
}
