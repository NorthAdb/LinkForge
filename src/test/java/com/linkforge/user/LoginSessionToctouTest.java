package com.linkforge.user;

import com.linkforge.auth.RefreshToken;
import com.linkforge.auth.SessionService;
import com.linkforge.auth.mapper.RefreshTokenMapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.common.ratelimit.RedisRateLimiter;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.security.JwtService;
import com.linkforge.user.entity.UserAccount;
import com.linkforge.user.mapper.TenantMapper;
import com.linkforge.user.mapper.UserAccountMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2-B #8b unit tests: verifies {@link SessionService#startSession(Long, int, String, jakarta.servlet.http.HttpServletRequest)}
 * aborts with 401 and mints zero refresh tokens whenever token_version, password_hash,
 * or account active status changed between BCrypt verification and row-lock acquisition.
 */
class LoginSessionToctouTest {

    private RefreshTokenMapper refreshTokenMapper;
    private UserAccountMapper userAccountMapper;
    private SessionService sessionService;
    private MockHttpServletRequest httpRequest;

    @BeforeEach
    void setUp() {
        refreshTokenMapper = mock(RefreshTokenMapper.class);
        userAccountMapper = mock(UserAccountMapper.class);
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        sessionService = new SessionService(
                refreshTokenMapper,
                userAccountMapper,
                mock(TenantMapper.class),
                mock(JwtService.class),
                mock(PasswordEncoder.class),
                mock(RedisRateLimiter.class),
                new LinkForgeProperties(),
                new SimpleMeterRegistry(),
                txManager);
        httpRequest = new MockHttpServletRequest();
        httpRequest.setRemoteAddr("127.0.0.1");
    }

    private static UserAccount activeUser(int tokenVersion, String passwordHash) {
        UserAccount user = new UserAccount();
        user.setId(42L);
        user.setTenantId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        user.setDeleted(0);
        user.setTokenVersion(tokenVersion);
        user.setPasswordHash(passwordHash);
        return user;
    }

    @Test
    void matchingVersionAndHashMintsRefreshToken() {
        when(userAccountMapper.selectForUpdate(42L)).thenReturn(activeUser(2, "$2a$10$hashA"));

        String raw = sessionService.startSession(42L, 2, "$2a$10$hashA", httpRequest);
        assertNotNull(raw);
        verify(refreshTokenMapper).insert(any(RefreshToken.class));
    }

    @Test
    void bumpedTokenVersionRejectsLoginWithoutMintingRefreshToken() {
        // Concurrent logout-all bumped token_version from 2 -> 3 during BCrypt
        when(userAccountMapper.selectForUpdate(42L)).thenReturn(activeUser(3, "$2a$10$hashA"));

        BizException ex = assertThrows(BizException.class,
                () -> sessionService.startSession(42L, 2, "$2a$10$hashA", httpRequest));
        assertEquals(401, ex.getCode());
        verify(refreshTokenMapper, never()).insert(any(RefreshToken.class));
    }

    @Test
    void changedPasswordHashRejectsLoginWithoutMintingRefreshToken() {
        // Concurrent password change/reset altered password_hash during BCrypt
        when(userAccountMapper.selectForUpdate(42L)).thenReturn(activeUser(2, "$2a$10$hashB"));

        BizException ex = assertThrows(BizException.class,
                () -> sessionService.startSession(42L, 2, "$2a$10$hashA", httpRequest));
        assertEquals(401, ex.getCode());
        verify(refreshTokenMapper, never()).insert(any(RefreshToken.class));
    }

    @Test
    void disabledOrDeletedUserRejectsLoginWithoutMintingRefreshToken() {
        UserAccount disabled = activeUser(2, "$2a$10$hashA");
        disabled.setStatus(0);
        when(userAccountMapper.selectForUpdate(42L)).thenReturn(disabled);

        BizException ex = assertThrows(BizException.class,
                () -> sessionService.startSession(42L, 2, "$2a$10$hashA", httpRequest));
        assertEquals(401, ex.getCode());
        verify(refreshTokenMapper, never()).insert(any(RefreshToken.class));
    }
}
