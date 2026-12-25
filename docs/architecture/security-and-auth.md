# 安全、鉴权与门禁设计

本文档描述 LinkForge 的多租户身份认证、RBAC 权限模型、滑动窗口限流、密码短链、本地域名门禁与 Webhook SSRF 防护设计。

---

## 1. 多租户认证与会话安全

### 令牌生命周期与原子轮换
- **双令牌结构**：Access Token 有效期默认 `1h`（`JWT_EXPIRE_HOURS`），携带 `tv`（`token_version`）声明；Refresh Token 有效期默认 `30d`（`LINKFORGE_REFRESH_EXPIRE_DAYS`），服务端仅存储 SHA-256 哈希。
- **单次轮换与重用撤族**：`POST /api/auth/refresh` 通过条件更新实现原子单次轮换并建立新旧行 `replaced_by` 关联。若已轮换的旧 Token 在 10 秒宽限期之外再次被使用，立即判定为凭据泄露，撤销整个 Token Family 并自增 `token_version`。失败响应统一返回 `401`，不暴露具体原因。
- **逐请求状态复查与即时吊销**：`JwtAuthFilter`（及 `ApiKeyAuthFilter`）在每次认证请求中回查用户行；一旦用户被禁用、删除或 `tv` 与库中 `token_version` 不一致，旧令牌在下一个请求立即失效。
- **全局锁序原子撤销**：Refresh 轮换、单点登出、`logout-all`、改密、管理员重置及成员禁用/删除均在用户行锁内串行执行，`token_version` 采用 SQL 原子自增，杜绝“并发轮换复活已撤销会话”竞态。
- **认证存储故障语义**：当认证过滤器回查用户或 API Key 遇数据库异常时，稳定返回 **`503`**（`authentication store unavailable`），既不误报 `401` 误导客户端登出，也不泄漏容器 `500` 堆栈；公开无凭据接口不查库、不受影响。

### 登录防护、并发窗口收口与敏感接口隔离
- **双桶限流与恒定时序**：登录同时受 IP 桶（5 次 / 10 分钟）与账号桶（租户+用户名，5 次 / 10 分钟）限制，任一桶满返回 `429`。无论账号是否存在或已禁用，失败路径恒执行一次 BCrypt 计算，消除时序侧信道。
- **登录验密到建会话 TOCTOU 收口**：`AuthService.login()` 验密通过后返回携带验密前 `tokenVersion` 与 `passwordHash` 的 `UserAccount`，随后 `SessionService.startSession(userId, expectedTokenVersion, expectedPasswordHash, request)` 在获取用户行锁（`SELECT ... FOR UPDATE`）后再次校验账号活跃状态、`token_version` 与 `password_hash`。若在慢速 BCrypt 校验与创建会话之间发生了并发 `logout-all`、改密或禁用操作，直接拒绝返回 `401` 且不写入任何 Refresh Token。
- **JWT-only 敏感接口隔离**：`SecurityConfig` 显式要求 `/api/auth/logout-all` 与 `/api/auth/change-password` 必须具备 `ROLE_USER`（且 `AuthController` 二次防御性校验 `apiKeyScope == null`）。未认证返回 `401`，API Key（`ROLE_API_KEY`）调用返回 `403`，避免业务集成密钥越权吊销交互会话或修改密码。
- **平台级运维凭证门禁（`BloomAdminController`）**：全局 Bloom 手动重建接口 `POST /api/admin/bloom/rebuild` 在保留租户 `ADMIN` JWT 校验的基础上，强制要求配置非空 `LINKFORGE_ADMIN_OPS_TOKEN` 并与请求头 `X-Admin-Token` 常量时间（`MessageDigest.isEqual`）比对一致；未配置时 fail-closed 返回 `403`，避免任意自助注册租户管理员跨租户触发全表扫描与全局 Bloom 重建。

---

## 2. 团队协作与 RBAC 护栏

- **双角色模型**：租户内区分 `ADMIN` 与 `MEMBER`；开放注册创建人及引导账号默认为 `ADMIN`，加入已有租户只能通过一次性邀请。
- **一次性邀请**：`ADMIN` 签发的邀请（默认 7 天有效）仅在创建响应回显一次明文，库内只存 SHA-256 哈希；接受邀请时未知/过期/已撤销/已使用统一返回 `401` 防枚举，建号与消耗邀请在同一事务内完成。
- **最后一名 `ADMIN` 护栏**：成员角色变更、禁用与逻辑删除事务的第一条语句即对租户行加 `SELECT ... FOR UPDATE` 悲观锁，并在锁内以当前读统计活跃 `ADMIN` 数，防止两名管理员并发互降或互删导致租户失去管理员。
- **强制改密与密钥联动吊销**：管理员重置成员密码时，同事务生成一次性临时口令、置位 `must_change_password`、递增 `token_version`、撤销全部 Refresh Token，并**永久撤销该成员名下全部 API Key**。在完成改密前，除改密/登出/刷新外的请求一律返回 `403 PASSWORD_CHANGE_REQUIRED`。

---

## 3. 滑动窗口限流与可信客户端 IP

### Redis ZSET + Lua 滑动窗口日志
- 所有分钟级入口（注册、登录、刷新、登出、接受邀请、建链、批量导入、跳转、解锁、API Key 分钟配额）均采用 **Redis ZSET + Lua 滑动窗口日志**：
  - 窗口时钟取自 Redis `TIME`，消除多实例 JVM 时钟漂移；
  - 仅被放行的请求写入 ZSET 占位（被拒请求不占名额）；
  - 每个 `429` 响应精确计算并返回 `Retry-After` 秒数；
  - Redis 异常时显式 **fail-open** 放行并递增 `linkforge.ratelimit.failopen`。
- API Key 日配额采用原子 Lua 固定窗口脚本（`fixed_window.lua`，单次执行 `INCR` 并在首次写入或 `TTL == -1` 时设置/自愈过期时间），按统一业务时区 `LINKFORGE_TIMEZONE`（默认 `Asia/Shanghai`）零点重置；Redis 异常时同样显式 **fail-open** 放行并递增 `linkforge.ratelimit.failopen`。

### 客户端 IP 安全解析（`ClientIps`）
- 默认 `LINKFORGE_TRUST_XFF=false`：直接读取 socket 对端 `request.getRemoteAddr()`，忽略客户端可伪造的 `X-Forwarded-For`。
- 开启 `LINKFORGE_TRUST_XFF=true`（仅在可信反代后启用）：
  - 跨全部 `X-Forwarded-For` 头取**最右侧非空项**（由最近一层可信反代追加的真实客户端地址，忽略最左侧可伪造项）；
  - 使用 Guava `InetAddresses.isInetAddress` 严格校验 IPv4/IPv6 字面量（零 DNS 查询，自动剥离可选 IPv6 `[...]` 括号及 `%zone`）；
  - 若最右侧项非法、包含控制字符/空白或为主机名，直接回退至 `request.getRemoteAddr()`（绝不向左回退采信未受信任字段）；
  - 全局钳制解析结果长度 ≤ 64 字符（`ClickRecordService` 同步防御截断），杜绝 `VARCHAR(64)` 写入溢出导致认证 500 或点击静默丢失。

---

## 4. 密码短链与本地域名门禁

### 密码保护短链
- 建链/改链设置 `accessPassword`（4–64 字符）后，库内仅存 BCrypt 哈希，明文与哈希永不出现在 API 响应、CSV 导出或日志中。
- 解锁接口 `POST /r/{code}/unlock` 严格坚持 **先两级限流（同 IP 同码 5 次/300s + 同码总量 50 次/300s），后执行 BCrypt 校验**，防止高开销哈希成为 CPU DoS 放大器；`RedirectResolutionService.unlock()` 在校验前对输入密码执行 `.trim()` 规范化，与建链/改链时的首尾空白裁剪行为保持一致。
- 解锁成功后下发 `HttpOnly`、`SameSite=Lax` 的签名 Cookie `lf_ac_{code}`（值格式 `{exp}.{HMAC-SHA256}`），签名绑定 `linkId + code + exp + pwdVer`，修改或清除密码后旧 Cookie 立即失效。
- `LinkAccessTokens` 对畸形 Base64 或非法格式 Cookie 安全捕获 `IllegalArgumentException` 并返回验证失败，不再触发 HTTP 500。

### 本地域名名单门禁
- **定位与边界**：LinkForge 面向合法短链投放，提供的是“本地域名名单门禁 + userinfo 伪装拦截”，而非外部实时信誉扫描引擎（跳转热路径零外部网络调用）。
- **匹配机制**：`TargetPolicy` 规范化 host（去尾点、小写、IDN punycode）后按 label 边界逐级后缀查 `Set`，时间复杂度 **`O(labels)`**（零逐条前缀拼接与全表扫描），`BLOCK` 优先于 `WARN`；对 `https://paypal.com@evil.com` 类 userinfo 伪装在建链/改链时始终 `400` 拒绝、对存量链跳转展示 `WARN` 警示页。
- **热加载与可选恶意源**：`PhishingPolicy` 启动时固定基础配置集合（`baseBlock`/`baseWarn`），`reload()` 按文件 `FileTime` 变更重新解析名单文件并仅与基础集合合并（配置文件删行即时生效，文件不可读或消失时 fail-safe 保留旧快照）；可选开启 `LINKFORGE_MALICIOUS_FEED_ENABLED=true` 定时同步 URLhaus hostfile 落库并合入内存 `BLOCK` 快照，`last_success` 严格记录快照成功应用时刻。
- **页面安全头**：拦截页（403）与警示页（200）均零 JS、零外链资源、全动态值 HTML 转义，并附带 `Content-Security-Policy: default-src 'none'`。
- **判定优先级**：`域名 BLOCK (403)` → `密码锁 (200/401)` → `域名 WARN (200)` → `非人点击跳过判断` → `302 跳转`。

---

## 5. API Key 与 SSRF 钉死 Webhook

### 双 Scope API Key
- 明文格式 `lfk_{8位前缀}_{32位Base62}` 仅在创建时返回一次，服务端按 `SHA-256` 唯一索引逐请求查库，吊销即刻生效。
- 支持 `USER`（默认，仅本人资源）与 `TENANT`（仅租户 `ADMIN` 可签发，租户内资源可读改删查，写操作仍记创建者）双 Scope。
- 权限白名单限定 `/api/links/**`；访问 `/api/keys/**`、`/api/webhooks/**`、`/api/auth/logout-all`、`/api/auth/change-password`、`/actuator/**` 均拒绝 `403`。

### Webhook 加密、并发投递与 DNS Rebinding 防护
- **静态加密、掩码与防重放**：Endpoint Secret 采用 AES-256-GCM 加密落库（主密钥 `LINKFORGE_WEBHOOK_SECRET_KEY`）；管理接口返回的 `secretMasked` 由解密后的明文生成安全前缀掩码（`whsec_****` 形态，如保留 `whsec_` 与前 4 字符、不可读时降级为 `****`，永不切片 `v1:` 密文 IV 字节或回显完整密钥）；投递携带 `X-LinkForge-Event-Id`、`X-LinkForge-Timestamp`（±300s 容差）与 `X-LinkForge-Signature: v1=HMAC-SHA256(secret, ts + "." + rawBody)`；Payload 最小化，不含原始 IP 与完整 UA/Referer。
- **多实例租约认领与有界并发投递（Flyway V23）**：`WebhookDeliveryRelay` 在短事务中通过 `FOR UPDATE SKIP LOCKED` 认领到期 `PENDING` 行与租约过期 `PROCESSING` 行（使用 DB 时钟 `locked_until` + `idx_webhook_del_status_lock` 索引，`LINKFORGE_WEBHOOK_RELAY_LEASE_SECONDS` 默认 `60s`），在事务外通过有界工作线程池（`LINKFORGE_WEBHOOK_RELAY_CONCURRENCY`，默认 `8`，上限 32，`@PreDestroy` 优雅停机）并行发包并以 `CompletableFuture.allOf` 汇合，消除多实例重复投递与慢/超时下游造成的跨租户队头阻塞；重试退避采用移位截断与溢出保护，结果回写严格校验 `status = 'PROCESSING'` 并清空 `locked_until`。同时为 `lf_webhook_delivery` 增补 `(endpoint_id, id)` 索引加速端点维度查询。
- **SSRF 与 DNS Rebinding TOCTOU 封堵**：
  - 保存配置与每次出站前双重校验：仅允许 `http`/`https`，禁止 userinfo，拒绝解析出的环回、私网、链路本地（含 `169.254.169.254`）、CGNAT、IPv6 ULA，以及 **`::ffff:0:0:0/96`（SIIT）、`64:ff9b::/96`（Well-Known NAT64）、`64:ff9b:1::/48`（Local-Use NAT64）、`2001::/32`（Teredo）、`100::/64`（Discard-Only）与 `2001:db8::/32`（Documentation）** 特殊 IPv6 保留/转换网段，并禁止跟随 HTTP 重定向。
  - 出站采用 **Apache HttpClient 5 + 自定义 `DnsResolver`**（`PinnedHttpSender`）：单次 DNS 解析 → 全部解析 IP 过黑名单校验 → 连接阶段仅允许连向此次校验通过的地址集合，同时规范化剥离 IPv6 字面量方括号 `[...]`（确保合法公网 IPv6 字面量 URL 正确匹配），保留原始 Host 头、TLS SNI 与证书域名校验，彻底关闭“校验与建连之间二次 DNS 解析”的 Rebinding 窗口。
  - **边界说明**：端口白名单与独立出口代理隔离留待公网部署场景按需补充。
