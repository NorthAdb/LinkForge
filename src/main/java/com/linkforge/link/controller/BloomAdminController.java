package com.linkforge.link.controller;

import com.linkforge.common.exception.BizException;
import com.linkforge.common.result.ApiResponse;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.link.support.CodeBloomFilter;
import com.linkforge.security.AuthUser;
import com.linkforge.security.UserContext;
import com.linkforge.user.entity.UserAccount;
import com.linkforge.user.mapper.UserAccountMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * C2 wave B (D-C2-12) + P2-A #2: manual Bloom rebuild trigger. Rebuilds the global
 * JVM-wide filter across all tenants, so it is gated behind a dedicated platform ops
 * credential ({@code linkforge.admin.ops-token} via {@code X-Admin-Token}, fail-closed
 * when blank) in addition to an interactive tenant ADMIN JWT (defense in depth;
 * {@code SecurityConfig} already rejects API keys at the filter chain).
 */
@RestController
@RequestMapping("/api/admin/bloom")
@RequiredArgsConstructor
public class BloomAdminController {

    public static final String OPS_TOKEN_HEADER = "X-Admin-Token";

    private final UserAccountMapper userAccountMapper;
    private final CodeBloomFilter codeBloomFilter;
    private final LinkForgeProperties properties;

    @PostMapping("/rebuild")
    public ApiResponse<Map<String, Object>> rebuild(
            @RequestHeader(value = OPS_TOKEN_HEADER, required = false) String opsToken) {
        AuthUser user = requireUser();
        String configured = properties.getAdmin().getOpsToken();
        if (configured == null || configured.isBlank()) {
            throw new BizException(403, "admin ops token not configured");
        }
        if (opsToken == null || !MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.UTF_8),
                opsToken.getBytes(StandardCharsets.UTF_8))) {
            throw new BizException(403, "forbidden");
        }
        UserAccount account = userAccountMapper.selectById(user.getUserId());
        // pre-V8 rows have a null role, which reads as MEMBER
        if (account == null || !"ADMIN".equals(account.getTenantRole())) {
            throw new BizException(403, "only a tenant ADMIN can trigger a bloom rebuild");
        }
        long codes = codeBloomFilter.rebuildManual();
        return ApiResponse.ok(Map.of("result", "ok", "codes", codes));
    }

    private static AuthUser requireUser() {
        AuthUser user = UserContext.get();
        if (user == null) {
            throw new BizException(401, "unauthorized");
        }
        return user;
    }
}
