package com.linkforge.link.controller;

import com.linkforge.common.exception.BizException;
import com.linkforge.common.result.ApiResponse;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.security.AuthUser;
import com.linkforge.security.UserContext;
import com.linkforge.user.entity.UserAccount;
import com.linkforge.user.mapper.UserAccountMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BloomAdminControllerTest {

    private final UserAccountMapper userAccountMapper = mock(UserAccountMapper.class);
    private final CodeBloomFilter codeBloomFilter = mock(CodeBloomFilter.class);
    private final LinkForgeProperties properties = new LinkForgeProperties();
    private final BloomAdminController controller =
            new BloomAdminController(userAccountMapper, codeBloomFilter, properties);

    @BeforeEach
    void setUp() {
        UserContext.set(new AuthUser(1L, 10L, "admin", null));
        UserAccount admin = new UserAccount();
        admin.setId(1L);
        admin.setTenantRole("ADMIN");
        when(userAccountMapper.selectById(1L)).thenReturn(admin);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void blankOpsTokenFailsClosedWith403() {
        properties.getAdmin().setOpsToken("");
        BizException ex = assertThrows(BizException.class, () -> controller.rebuild("anything"));
        assertEquals(403, ex.getHttpStatus());
        assertEquals("admin ops token not configured", ex.getMessage());
        verify(codeBloomFilter, never()).rebuildManual();
    }

    @Test
    void missingOrWrongOpsTokenReturns403() {
        properties.getAdmin().setOpsToken("secret-ops-token");
        BizException missing = assertThrows(BizException.class, () -> controller.rebuild(null));
        assertEquals(403, missing.getHttpStatus());
        assertEquals("forbidden", missing.getMessage());

        BizException wrong = assertThrows(BizException.class, () -> controller.rebuild("wrong-token"));
        assertEquals(403, wrong.getHttpStatus());
        assertEquals("forbidden", wrong.getMessage());
        verify(codeBloomFilter, never()).rebuildManual();
    }

    @Test
    void nonAdminRejectedEvenWithValidOpsToken() {
        properties.getAdmin().setOpsToken("secret-ops-token");
        UserAccount member = new UserAccount();
        member.setId(1L);
        member.setTenantRole("MEMBER");
        when(userAccountMapper.selectById(1L)).thenReturn(member);

        BizException ex = assertThrows(BizException.class, () -> controller.rebuild("secret-ops-token"));
        assertEquals(403, ex.getHttpStatus());
        verify(codeBloomFilter, never()).rebuildManual();
    }

    @Test
    void validOpsTokenAndAdminSucceeds() {
        properties.getAdmin().setOpsToken("secret-ops-token");
        when(codeBloomFilter.rebuildManual()).thenReturn(42L);

        ApiResponse<Map<String, Object>> resp = controller.rebuild("secret-ops-token");
        assertEquals(0, resp.getCode());
        assertEquals("ok", resp.getData().get("result"));
        assertEquals(42L, resp.getData().get("codes"));
        verify(codeBloomFilter).rebuildManual();
    }
}
