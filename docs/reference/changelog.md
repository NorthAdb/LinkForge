# 变更日志（Changelog）

本页按工程里程碑汇总 LinkForge 的重要架构演进、功能交付与安全修复。

---

## v3.1.0（2026-12）· 路由版本化、多实例扩展、核心链路加固与可观测收口

> **版本亮点**：在 `v3.0.0` 基础上演进至 Flyway **V16–V23**，完成版本化路由发布/回滚与按版本点击归因、RabbitMQ 4.4.1 升级、MySQL 同事务建链幂等、多实例租约化并发投递与流式大导出、核心服务模块化拆分，以及可观测与边界卫生收口。经同机 Linux（2 CPU / 1 GiB、并发 10、交替三轮 9000/9000 零错）实测验证：热路径 `lf_link_version` 查库由 `217–254` 降至 **`0`**，热 HEAD / 默认 GET / 仅 Outbox GET 中位吞吐较版本化前基线提升 **`+3.5%–+5.3%`**（详见 [性能压测报告](../benchmarks/redirect-benchmark.md)）。

### 可观测性与边界卫生收口
- **HTTP URI 标签白名单全量覆盖**：补齐 `HttpUriTagAllowList` 对全部受管 Spring MVC 路由模板的覆盖，消除合法管理接口在 Prometheus `http.server.requests` 中被折叠为 `uri="UNKNOWN"`；继续保持 `/r/{code}` 与 `/r/{code}/unlock` 参数化、未登记路径统一折叠为 `UNKNOWN`，确保低基数约束。
- **固定窗口限流原子 Lua 与降级指标**：新增 `fixed_window.lua` 将 `RedisRateLimiter.tryAcquireFixedWindow()` 的计数与 TTL 设置/自愈合并为原子操作，并在 Redis 故障降级放行时同步记录告警日志与 `linkforge.ratelimit.failopen` 计数。
- **Webhook 密钥掩码修复**：`WebhookService` 改为对解密后明文生成 `whsec_****` 前缀掩码（异常时安全回退 `****`），不再切片 AES-GCM `v1:` 密文 IV 字节。
- **密码短链解锁归一化**：`RedirectResolutionService.unlock()` 在 BCrypt 校验前对输入密码执行 `.trim()`，与建链/改链密码裁剪语义对齐。
- **统一业务时区配置**：新增 `linkforge.timezone`（环境变量 `LINKFORGE_TIMEZONE`，默认 `Asia/Shanghai`），统一 `ApiKeyAuthFilter` 自然日配额与 `ClickStatsService.versionReport()` 版本归因统计窗口时区口径。

### 多实例扩展、吞吐收口与架构治理（Flyway V23）
- **Outbox 与 Webhook 多实例租约及并发投递**：为 `lf_outbox` 与 `lf_webhook_delivery` 增加 `locked_until` 列与 `(status, locked_until, id)` 租约索引（Flyway V23）。`ClickOutboxRelay` 升级为 `FOR UPDATE SKIP LOCKED` 短事务认领 + 单周期有界多批排空（默认上限 20 批，解除单周期单批吞吐上限）；`WebhookDeliveryRelay` 升级为 `FOR UPDATE SKIP LOCKED` 认领 + 有界并发池（默认 8 线程、`@PreDestroy` 优雅停机）与防溢出指数退避，消除多实例重复投递与慢下游跨租户队头阻塞；`BacklogGauges` 同步计入 `PENDING` 与 `PROCESSING` 状态防假零积压抖动。
- **流式 10 万行 CSV 导出与统计索引优化**：`GET /api/links/{code}/clicks/export` 改为 `StreamingResponseBody` 按 1,000 行游标分批流式写出（前置索引溢出探测 `X-Export-Truncated`，保留 UTF-8 BOM 与公式中和），消除大导出堆内存 OOM 风险；Flyway V23 新增 `lf_click_log (link_id, clicked_at, ip)` 覆盖索引与 `lf_webhook_delivery (endpoint_id, id)` 索引，并清理 `ClickDailyMapper` 未使用查询方法、明确 `lf_click_daily` 的异步消费对账定位。
- **核心短链服务拆分与优雅关闭**：将原 1,614 行 `ShortLinkService` 按职责拆分为 `ShortLinkCrudService`（补充延迟清理线程池 `@PreDestroy` 优雅关闭）、`RedirectResolutionService`、`LinkRoutingVersionService` 与 `LinkBulkImportService`，原类精简为 120 行薄门面；`RedirectController` 直连 `RedirectResolutionService`。
- **运维门禁、域名引擎效能与安全深水区加固**：
  - `POST /api/admin/bloom/rebuild`（`BloomAdminController`）在租户 `ADMIN` JWT 基础上增加平台级 `X-Admin-Token` 常量时间校验（`LINKFORGE_ADMIN_OPS_TOKEN`，未配置 fail-closed 返回 403）。
  - 修复 `PhishingPolicy.reload()` 配置文件删行后不生效问题（改为基于不可变基础属性与当前文件重建），将 `TargetPolicy.matchesAny()` 从 `O(N)` 扫描优化为 `O(labels)` 后缀查表，并移除未使用死配置 `reject-userinfo`。
  - Webhook SSRF 补充拦截 SIIT (`::ffff:0:0:0/96`)、NAT64 (`64:ff9b::/96`、`64:ff9b:1::/48`)、Teredo (`2001::/32`)、Discard (`100::/64`) 与 Documentation (`2001:db8::/32`) 6 类 IPv6 保留/转换网段；修复 `PinnedHttpSender` 对 IPv6 字面量方括号 `[...]` 的匹配处理。
  - 关闭登录验密至建会话并发 TOCTOU 窗口：`SessionService.startSession()` 在获取用户行锁后复核活跃状态、`token_version` 与 `password_hash`，并发登出/改密/禁用时立即返回 401 且不写入任何 Refresh Token。

### 性能、正确性与安全修复（Flyway V22）
- **跳转热路径缓存修复与不可变快照缓存**：调整 `ShortLinkService` 判定顺序，将 Bloom 过滤器与空值缓存前置至 MySQL 主库查询之前；为不可变的 `(linkId, linkVersion)` 路由快照增加有界 Caffeine L1 缓存（前置在 `SingleFlight` 之前），消除热跳转对 `lf_link_version` 的重复查库，同时清理无效的后置缓存提示往返。
- **Bloom 过滤器原子重建**：重构 `CodeBloomFilter.rebuild()`，改为后台完整灌注并暂存重建期间并发写入的新短码后再原子替换，消除重建窗口内的假阴性 404 竞态。
- **解锁 Cookie 健壮性**：修复 `LinkAccessTokens` 解码畸形 Base64 Cookie 时未捕获 `IllegalArgumentException` 导致 HTTP 500 的问题。
- **API Key 权限边界收紧**：显式限制 `/api/auth/logout-all` 与 `/api/auth/change-password` 仅允许 JWT（`ROLE_USER`）访问，阻断 API Key 越权触发会话撤销或改密。
- **`X-Forwarded-For` 安全解析**：在 `trustXff=true` 模式下改为从最右侧可信代理追加项解析并校验 IP 字面量，全局钳制长度 ≤64 字符，防范头部伪造与 `VARCHAR(64)` 写入溢出。
- **分页与对账索引优化（Flyway V22）**：为 `pageOwn()` 补齐 `tenant_id` 条件，新增 `lf_short_link (tenant_id, created_by, deleted, id)` 索引；为 `ClickLogReconciler` 增加可配置回看窗口（默认 168 小时）与 `lf_click_log (event_id, clicked_at, id)` 索引，消除全表扫描。
- **开源文档体系重构**：新增 MIT `LICENSE`，将个人学习/源码教程/面试材料隔离至 `docs/study/`，将 `README.md` 精简为高信噪比项目首页，并拆分出 `docs/architecture/`、`docs/guides/`、`docs/reference/`、`docs/benchmarks/` 与 `docs/roadmap/`。

### 单条建链 MySQL 同事务幂等（Flyway V21）
- 将单条建链幂等结果表纳入短链及初始版本同一 MySQL 事务，确保双实例并发与 Redis 停服场景下仍可稳定重放原响应（同键异体返回 409），并兼容平滑读取迁移窗口内未过期的旧 Redis 幂等结果。

### 版本化投放、独立对账与 RabbitMQ 4.4.1 升级（Flyway V16–V20）
- **路由版本化与草稿预览**：新增 `lf_link_version` 不可变快照表、乐观锁 `expectedVersion` 校验、只读规则预览（`/preview`）、历史版本查询与安全回滚（`/rollback`），以及按实际生效版本归因的点击统计（`/stats/versions`）。
- **可靠性与对账增强**：修复 Outbox 发布器在 RabbitMQ `ReturnCallback` 触发时误标 `SENT` 的缺陷；补充独立事件对账脚本（`reconcile-clicks.mjs`）与双 Relay 故障演练；修复变体维度桶大小写排序规则（V16）；增加积压采样最老年龄指标与告警规则。
- **基础设施与端到端回归**：完成 RabbitMQ `3.13.7 → 4.2.9 → 4.4.1` 升级与冷恢复验证；在 CI 中新增 Playwright / Chromium 真实浏览器回归与同机 Linux 跳转性能对照基线。

---

## v3.0.0（2026-11-08）· 会话安全、团队协作与动态路由

- **会话安全与多租户 RBAC（Flyway V11–V12）**：引入 Access(1h) + Refresh(30d) 单次原子轮换与超宽限重用撤族机制、`token_version` 原子自增与逐请求状态复查、登录 IP + 账号双桶限流与恒定 BCrypt 时序、租户一次性邀请、ADMIN/MEMBER 角色管理、行锁保护最后一名 ADMIN，以及管理员重置密码连带撤销全部 API Key 与强制改密墙。
- **动态条件路由与 A/B 诊断（Flyway V13–V15）**：支持按设备/OS/语言/跨午夜时间窗（按开窗日归属星期）收窄候选变体；提供卡方拟合优度诊断与适用性门控（条件路由或窗口内配置变更时返回 `NOT_APPLICABLE`）；新增链接标签与关键词检索、原始点击 CSV 导出（10 万行上限 + 公式中和）、可选 URLhaus 恶意域名源定时同步，以及 Webhook 聚合冲刷单调 `flush_seq`。
- **可观测与可维护性收口**：新增 `X-Correlation-Id` 全链路响应头与日志关联、认证存储故障返回稳定 503、`stats` 同一可重复读快照查询，以及 `ClickRecordService` 点击记账 fail-open（MySQL 只读下 GET 仍返回 302）。
- **Webhook SSRF DNS Rebinding 防护**：基于 Apache HttpClient 5 与自定义 `DnsResolver` 实现“单次解析 → 全地址校验 → 仅向已校验地址建连”，保留原 Host/SNI/TLS 证书校验并关闭重定向跟随；配套 Redis / Webhook / MySQL 只读三段故障演练脚本 `fault-drill.sh`。
- **A/B 分流、批量 CSV 与开放能力增强（Flyway V8–V10）**：单链多目标权重分流、RFC4180 自研批量 CSV 导入（≤100 行部分成功 + 文件行号回溯 + 幂等支持）、ZXing 二维码与短时 HMAC 签名分享、UTM 写时合并、USER/TENANT 双 Scope API Key、Webhook 聚合摘要推送、多实例 Bloom/L1 Redis pub/sub 广播与 `os`/`browser` 维度分析。

---

## v2.0.0（2026-10-25）· 高可用读路径、Outbox 统计与安全门禁

- **读路径与缓存体系**：引入 Guava Bloom 过滤器、Redis 空值缓存与 TTL 抖动、Caffeine L1 本地缓存、`SingleFlight` 并发回源合并。
- **可靠点击管道与维度分析**：落地 Transactional Outbox（同事务落库 + Confirm/Return 投递 + 消费端 `eventId` 幂等去重 + 死信队列 + 定时对账 + 过期 `SENT` 行清理）与 `device` / `referer_host` 预聚合维度分析。
- **限流、安全与开放能力**：全入口升级为 Redis ZSET + Lua 滑动窗口日志（采用 Redis `TIME` 消除时钟漂移）；新增 BCrypt 密码短链（先两级限流后校验）、本地域名名单门禁（BLOCK/WARN）、非人预取与预览 bot 过滤、SHA-256 API Key、AES-256-GCM 加密 HMAC Webhook。
- **工程与观测基建**：接入 Flyway 版本化迁移、令牌守卫 `/actuator/prometheus`、自动 Provision Grafana SLO 看板与 `prod` 安全收紧配置。

---

## v1.0.0（2026-10-24）· 基础闭环

- 完成多租户认证、短链 CRUD、写穿与延迟双删缓存、302 跳转、RabbitMQ 异步统计聚合、建链幂等与冲突重试、基础限流、Docker Compose 依赖编排与 Testcontainers CI 基线。
