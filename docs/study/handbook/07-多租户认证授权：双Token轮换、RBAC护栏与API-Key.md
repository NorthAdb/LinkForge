# 07 · 多租户认证授权：双 Token 轮换、RBAC 护栏与 API Key

> **返回总览**：[00-全景学习地图与128题映射.md](00-全景学习地图与128题映射.md) ｜ **上一章**：[06-幂等消费、统计口径分层、对账自愈与流式导出.md](06-幂等消费、统计口径分层、对账自愈与流式导出.md) ｜ **下一章**：[08-Webhook加密、聚合缓冲与SSRF-DNS-Rebinding钉死.md](08-Webhook加密、聚合缓冲与SSRF-DNS-Rebinding钉死.md)  
> **联动仓库产品文档**：[安全、鉴权与门禁设计](../../architecture/security-and-auth.md) ｜ [REST API 参考](../../reference/api-reference.md)  
> **本章串联基础题**：`Spring-06/08/09/13/14/15` · `Net-04/06/07/10/13/14/15/16/18` · `MySQL-02/13/15/16/17` · `Redis-03/10` · `JUC-08/17` · `Dist-10/12`

---

## 一、多身份安全链与会话轮换全景

![多身份安全链、Refresh 轮换与 RBAC 护栏](diagrams/05-auth-rbac-and-session-rotation.svg)

> **交互原图**（点击节点查看安全过滤器顺序与异常出口源码定位）：[05-auth-rbac-and-session-rotation.html](diagrams/05-auth-rbac-and-session-rotation.html)

安全模块是 LinkForge **防漏洞思维最密集**的一块。这里没有“挂个 JWT Filter 就完事”的玩具代码，而是系统封堵了：**四身份共存顺序冲突、认证库故障误登出、BCrypt 到建会话 TOCTOU、Refresh 窃取重用、并发互降最后一名 ADMIN、伪造 `X-Forwarded-For` 绕过限流**等 6 个真实生产安全隐患。

---

## 二、Spring Security 6 四重凭据过滤链（联动 `Spring-08/09/13/14/15`、`Net-16`、`Dist-12`）

- **源码坐标**：[SecurityConfig.java](../../../src/main/java/com/linkforge/security/SecurityConfig.java)、[MetricsScrapeTokenFilter.java](../../../src/main/java/com/linkforge/security/MetricsScrapeTokenFilter.java)、[JwtAuthFilter.java](../../../src/main/java/com/linkforge/security/JwtAuthFilter.java)、[ApiKeyAuthFilter.java](../../../src/main/java/com/linkforge/security/ApiKeyAuthFilter.java)、[QrShareAuthFilter.java](../../../src/main/java/com/linkforge/security/QrShareAuthFilter.java)、[UserContext.java](../../../src/main/java/com/linkforge/security/UserContext.java)

### 2.1 四把过滤器为什么必须按这个精确顺序挂载？
在 [SecurityConfig.java](../../../src/main/java/com/linkforge/security/SecurityConfig.java#L99-L102) 中，过滤链挂载顺序是：
`MetricsScrapeTokenFilter` → `JwtAuthFilter` → `ApiKeyAuthFilter` → `QrShareAuthFilter`

1. **`MetricsScrapeTokenFilter` 必须在 `JwtAuthFilter` 之前**：因为 Prometheus 抓取 `/actuator/prometheus` 同样使用 `Authorization: Bearer <scrape-token>` 请求头！如果不排在前面抢先消费并授予 `ROLE_METRICS`，就会被 `JwtAuthFilter` 当成非法 JWT 拦截报 401！
2. **`JwtAuthFilter` 逐请求回查 `token_version`（`Net-13`）**：解决纯无状态 JWT 无法即时吊销的痛点——每次认证请求核验 JWT 签名后回查用户行，一旦账号被禁用、逻辑删除或 `jwt.tv != db.token_version`，旧令牌在**下一个请求立刻失效**！
3. **`ApiKeyAuthFilter` 严禁双凭据混传**：如果同一请求既带 `Authorization: Bearer` 又带 `X-API-Key`，直接返回 `400` 拒绝歧义身份；且 `ROLE_API_KEY` 仅放行 `/api/links/**` 能力白名单，访问 `/api/keys/**`、`/api/webhooks/**`、`/api/auth/logout-all`、`/api/auth/change-password`、`/actuator/**` 一律 **`403`**（`Spring-15`）！
4. **`QrShareAuthFilter` 最小权限收尾**：仅对 `GET /api/links/{code}/qr.png` 验签短时 HMAC 分享令牌，授予 `ROLE_QR_SHARE`。
5. **为何认证库挂了返回 `503` 而不是 `401` 或 `500`？（`Dist-12`、`Net-04`）**：
   - `JwtAuthFilter` 与 `ApiKeyAuthFilter` 回查 MySQL 遇 `DataAccessException` 时显式返回 **`503 authentication store unavailable`**——如果误报 `401`，前端会把所有在线正常用户全部踢回登录页；如果放任报 `500`，会暴露容器异常；而公开跳转 `/r/**` 不查认证库，完全不受影响！
6. **401 vs 403 独立收口与 CSRF 边界（`Spring-08/14/15`、`Net-16`）**：
   - Security Filter 异常在 `DispatcherServlet` 之前，不进 `@RestControllerAdvice`，由 `AuthenticationEntryPoint`（401）和 `AccessDeniedHandler`（403）直接写统一 JSON；
   - 所有受保护 API 均通过显式 Header（`Authorization` / `X-API-Key`）传凭证而非 Cookie，因此可安全关闭 CSRF；
   - 显式放行 `DispatcherType.ASYNC` 兼容第 06 章的 `StreamingResponseBody` 导出。

---

## 三、登录防爆破、TOCTOU 收口与双 Token 原子轮换（联动 `Net-10/14/18`、`MySQL-15/17`、`Spring-06`）

- **源码坐标**：[AuthService.java](../../../src/main/java/com/linkforge/user/service/AuthService.java)、[SessionService.java](../../../src/main/java/com/linkforge/auth/SessionService.java)

### 3.1 登录防枚举 + BCrypt-to-Session TOCTOU 收口（极大亮点！）
1. **双桶限流 + 恒定时序（`Net-10/18`）**：登录同时检查 **IP 桶（5 次 / 10 分钟）** 与 **账号桶（租户+用户名，5 次 / 10 分钟）**；无论账号不存在、已禁用还是密码错，**一律执行一次 BCrypt 计算并统一返回 `401 invalid credentials`**，彻底消除响应时间差暴露账号是否存在的侧信道！
2. **为什么不持 DB 行锁跑 BCrypt，却又不会出现竞态？（`Spring-06`、`MySQL-17`）**：
   - BCrypt 耗时数十毫秒，严禁放进 MySQL 事务持锁执行；但如果事务外验完密码再建会话，中间可能发生并发的“管理员禁用账号 / 用户改密 / `logout-all`”！
   - LinkForge 的闭环写法（[SessionService.java](../../../src/main/java/com/linkforge/auth/SessionService.java#L117-L141)）：`AuthService.login()` 验密通过后把验密前的 `(expectedTokenVersion, expectedPasswordHash)` 传给 `SessionService.startSession(...)` → 后者在**短事务内锁住 `user` 行（`SELECT ... FOR UPDATE`）**后再次校验 `isActive`、`token_version` 与 `password_hash` 未发生变化才签发 Refresh Token，否则立刻中止返 `401`！

### 3.2 Refresh Token 单次轮换、10 秒宽限期与重用撤族（`Net-14`）
- **明文不落库**：Refresh Token 仅签发时返回一次，服务端 `lf_refresh_token` 只存 `SHA-256` 哈希，并按设备登录分配独立 `family_id`（单端登出不影响其他设备）。
- **原子单次轮换 + 宽限期防误杀**：
  - `POST /api/auth/refresh` 在 `user` 行锁内校验旧 Token → 插入新后继 Token → 原子回写 `replaced_by`；
  - 若已轮换的旧 Token 在 **10 秒宽限期（`REUSE_GRACE_SECONDS = 10`）** 内再次提交（常见于移动端弱网重复点击或并发刷新），返回 401 但**保留会话族不误杀**；
  - 若在 **10 秒宽限期之外**再次出现，立即判定为凭据遭窃取（**Reuse Detection**）：**吊销该 `family_id` 全部 Refresh Token + SQL 原子自增 `token_version` 踢废所有已签发 Access Token**，递增 `linkforge.refresh.reuse_kill` 指标！
- **全局锁序防死锁（`MySQL-17`）**：`SessionService` 与 `TeamService` 全链路严格遵守 **`tenant 行 → user 行 → refresh 行`** 单向加锁顺序，杜绝并发刷新与 `logout-all`/改密/禁用之间发生死锁或“并发轮换复活已吊销会话”！

---

## 四、团队协作、最后一名 `ADMIN` 悲观锁护栏与 API Key 治理（联动 `MySQL-13/15/16`、`Net-14/15`、`Redis-10`）

- **源码坐标**：[TeamService.java](../../../src/main/java/com/linkforge/user/service/TeamService.java)、[ApiKeyService.java](../../../src/main/java/com/linkforge/apikey/service/ApiKeyService.java)、[fixed_window.lua](../../../src/main/resources/redis/fixed_window.lua)

1. **一次性邀请（`TeamService`）**：明文仅创建时回显一次，库内存 `SHA-256`；接受邀请时未知/过期/已撤销/已使用统一返回 `401` 防枚举；建号与核销邀请在同一本地事务原子完成。
2. **最后一名 `ADMIN` 护栏（为什么 MVCC 快照读会失效？联动 `MySQL-13/15`）**：
   - 假设租户只剩 Admin A 和 Admin B，两人同时发请求把对方降级为 `MEMBER`。如果只用普通 `SELECT COUNT(*) WHERE role='ADMIN'`（MVCC 快照读），两人都会看到 `count == 2` 并同时放行，最终租户 **0 个管理员彻底锁死**！
   - 解法：`TeamService.updateMember()` / `removeMember()` 事务**第一条语句**即对租户行执行 `tenantMapper.selectForUpdate(tenantId)`（当前读悲观锁），在锁内重算活跃 `ADMIN` 数量，确保两名管理员操作严格串行！
3. **管理员重置密码联动吊销**：同事务生成一次性临时口令 → 置 `must_change_password = true` → 自增 `token_version` → 吊销全部 Refresh Token → **永久撤销该成员名下全部 API Key**！在完成改密前，除改密/登出/刷新外所有接口一律返回 `403 PASSWORD_CHANGE_REQUIRED`。
4. **双 Scope API Key 与双维配额（`Net-14`、`Redis-10`）**：
   - 格式 `lfk_{8位前缀}_{32位Base62}`，数据库按 `SHA-256` 唯一索引逐请求查库，吊销即时生效；
   - 支持 `USER`（默认，仅本人短链）与 `TENANT`（仅 `ADMIN` 可签发，租户内短链可读写）；
   - 配额校验由两段 Lua 协同：分钟级走 `sliding_window.lua`；日配额走 `fixed_window.lua`（按 `LINKFORGE_TIMEZONE` 零点过期，`INCR` + `TTL == -1` 自动自愈防永久死键！）。

---

## 五、防伪造真实客户端 IP 解析（`ClientIps`）（联动 `Net-06/07`、`MySQL-02`）

- **源码坐标**：[ClientIps.java](../../../src/main/java/com/linkforge/common/util/ClientIps.java)

很多项目写 `xff.split(",")[0]`（取最左侧 IP）直接给黑客送了绕过限流的漏洞——攻击者只需伪造请求头 `X-Forwarded-For: 1.2.3.4` 就能每次换一个假 IP 无限刷接口！

LinkForge 的 `ClientIps.resolve(request, trustXff)` 严格实现生产级防伪造规则：
1. 默认 `LINKFORGE_TRUST_XFF=false`：直接忽略所有 XFF 头，取 TCP 对端 `request.getRemoteAddr()`；
2. 开启 `LINKFORGE_TRUST_XFF=true`（仅在可信反代后开启）：跨全部 `X-Forwarded-For` 头取**最右侧非空项**（由离应用最近的可信 Nginx/LB 追加的真实客户端 IP）；
3. 用 Guava **`InetAddresses.isInetAddress`** 严格校验 IPv4/IPv6 字面量（**零 DNS 反向查询**，防慢 DNS 阻塞线程，`Net-07`；自动剥离 IPv6 `[...]` 与 `%zone`）；
4. 若最右侧项非法或为主机名，**直接回退到 `request.getRemoteAddr()`，绝不向左回退采信伪造段**；
5. 全局钳制长度 ≤ 64 字符（对齐数据库 `VARCHAR(64)`，`MySQL-02`），杜绝超长畸形头触发入库异常！

---

## 六、面试怎么讲与自检清单

### 30 秒口述版
> LinkForge 的安全体系基于 Spring Security 6 无状态过滤链，按 `MetricsToken → JWT → API Key → QR Share` 顺序隔离四种凭据并实现 401/403 独立收口与认证库故障 `503` 语义。登录采用双桶限流、恒定时序 BCrypt 以及行锁复查 `token_version`/`password_hash` 关闭验密到建会话的 TOCTOU 窗口；Refresh Token 做单次原子轮换、10 秒宽限期与重用全族吊销，所有会话与团队变更严守 `tenant → user → refresh` 全局锁序防死锁，并用租户行悲观锁守护最后一名 `ADMIN`。IP 解析默认不信 XFF，开启后严格取最右侧合法字面量并零 DNS 校验。

### 高频连环追问（3 题）
1. **为什么要把 `MetricsScrapeTokenFilter` 放在 `JwtAuthFilter` 前面？放后面会怎样？**
   - 答：Prometheus 抓取 `/actuator/prometheus` 也用 `Authorization: Bearer <token>`。如果 `JwtAuthFilter` 在前面，它会把抓取令牌当成 JWT 验签失败直接返回 401，导致指标采集彻底中断。
2. **你们 Refresh Token 轮换时，为什么允许 10 秒宽限期而不直接第一次重用就撤族？**
   - 答：真实客户端（尤其是多标签页浏览器或弱网重试）在几百毫秒内并发触发两次 `/refresh` 非常常见。如果零宽限直接撤族，会把正常在线用户频繁踢掉线；设置 10 秒宽限期（返回 401 但不杀家族），10 秒外再出现才触发全族吊销并递增 `token_version`，在安全性与可用性间取得最佳平衡。
3. **如果租户 A 的普通成员拿到了一把 `USER` Scope 的 API Key，他能通过 `GET /api/links/{租户B短码}` 或调用 `/api/auth/change-password` 越权吗？**
   - 答：都不能。① 接口权限层：`SecurityConfig` 规定 `/api/auth/change-password` 和 `/api/auth/logout-all` 必须具备 `ROLE_USER`（API Key 是 `ROLE_API_KEY`），过滤链直接拒成 `403`，Controller 还有二次防御检查；② 数据权限层：所有短链查询强制拼接 `tenant_id`（`USER` Scope 再拼 `created_by`），彻底封死水平越权（IDOR/BOLA，`Net-15`）。

### 源码自检清单
- [ ] 阅读 [SecurityConfig.java](../../../src/main/java/com/linkforge/security/SecurityConfig.java)，默写 4 个自定义 Filter 的精确注册顺序与角色白名单。
- [ ] 阅读 [SessionService.java](../../../src/main/java/com/linkforge/auth/SessionService.java#L117-L260)，追踪 `startSession` TOCTOU 复查与 `refresh` 重用撤族代码。
- [ ] 阅读 [ClientIps.java](../../../src/main/java/com/linkforge/common/util/ClientIps.java)，确认右侧提取、零 DNS 校验与不向左回退逻辑。
