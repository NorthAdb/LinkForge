# LinkForge 路线图与待办（Backlog）

本页记录 LinkForge 已登记但未排期的功能演进项，以及当前明确不做（Non-Goals）的边界。历史阶段交付与验收记录见 [变更日志](../reference/changelog.md) 与 [性能对照报告](../benchmarks/redirect-benchmark.md)。

## 开放登记项（未排期）

| 领域 | 事项 | 说明 |
|------|------|------|
| **路由与分析** | Geo 地理位置维度 | `device` / `referer_host` / `os` / `browser` / `variant` 已支持；IP 地理位置库引入与分流暂未纳入范围 |
| **路由与分析** | 实时点击流 / 转化实验 | 当前 A/B 诊断仅检验抽签分布拟合，不做转化漏斗与实时流式大屏 |
| **控制台体验** | 租户成员管理 UI | 后端已完成邀请、成员列表、改角色、禁用/移除与密码重置 API；单文件控制台暂未补齐成员管理界面 |
| **安全与治理** | Webhook 出口代理与端口白名单 | DNS Rebinding TOCTOU 已通过自定义 `DnsResolver` 封堵；出口代理隔离与自定义端口白名单留待公网部署时补充 |
| **安全与治理** | 恶意域名 Feed 流式上限与超大规模源治理 | 当前已支持 URLhaus 定时同步与本地快照；超大规模源的流式落库与条数/字节硬上限待按需扩展 |
| **安全与治理** | 短码防枚举与 API Key Retention | 例如 Keyed Permutation 短码生成、基于“从未使用的 Key”的自动过期清理策略 |
| **基础设施** | MySQL 8.4 LTS 升级与公网云部署 | 当前默认编排面向本地 Compose（MySQL 8 / Redis 7 / RabbitMQ 4.4.1）；`prod` profile 已预置安全收紧项，公网自定义域名与多实例指标聚合按部署场景推进 |

## 明确不做（Non-Goals）

- **独立前端 SPA**：保持单文件零构建控制台，聚焦后端核心能力，不引入前端构建链维护成本。
- **恶意域名 Feed 逐跳重定向校验**：保持跳转热路径零外部网络调用，仅做本地名单与快照判定。
- **通用熔断框架 / 微服务化拆分**：在单体多实例架构下通过显式 `fail-open`、限流与 Outbox 解耦保障主链路可用性，不引入 Spring Cloud / Seata 等重型框架。
- **AI / 向量检索 / 多机房多活**：不属于当前项目目标范围。

## 近期已闭环里程碑

- **v3.1.0 可观测与边界卫生收口（2026-12）**：
  - **Prometheus HTTP URI 标签全量白名单**：补齐 `HttpUriTagAllowList` 对全部受管 Spring MVC 接口的模板路径覆盖（消除有效业务接口在 Prometheus 中被折叠为 `uri="UNKNOWN"`），同时保持 `/r/{code}` 与 `/r/{code}/unlock` 参数化、未登记路径统一收敛为 `UNKNOWN`。
  - **API Key 固定窗口原子 Lua 与降级可观测**：`RedisRateLimiter.tryAcquireFixedWindow()` 升级为 `fixed_window.lua` 单脚本原子计数与 TTL 自愈（消除 `INCR` 后异常导致的无 TTL 永久键），Redis 故障时显式告警并递增 `linkforge.ratelimit.failopen`。
  - **Webhook 掩码、密码解锁与业务时区一致性**：修复 `WebhookService` 密钥掩码为基于解密后明文生成 `whsec_****` 前缀（不再切片 `v1:` 密文 IV 字节）；`RedirectResolutionService.unlock()` 对输入密码执行 `.trim()` 规范化与建链/改密保持一致；新增 `linkforge.timezone`（环境变量 `LINKFORGE_TIMEZONE`，默认 `Asia/Shanghai`）统一 `ApiKeyAuthFilter` 自然日配额与 `ClickStatsService.versionReport()` 时区口径。
- **多实例扩展、吞吐收口与架构治理（2026-12，Flyway V23）**：
  - **Outbox 与 Webhook 多实例租约 + 吞吐解除天花板**：`ClickOutboxRelay` 升级为 `FOR UPDATE SKIP LOCKED` 短事务租约认领与单周期有界多批排空（默认上限 20 批）；`WebhookDeliveryRelay` 升级为 `FOR UPDATE SKIP LOCKED` 租约认领 + 有界并发线程池（默认 8）与防溢出指数退避，消除多实例重复投递与慢下游队头阻塞；`BacklogGauges` 同步计入 `PENDING + PROCESSING` 租约中行防假零抖动。
  - **10 万行流式 CSV 导出与 UV 覆盖索引**：`GET /api/links/{code}/clicks/export` 改为 `StreamingResponseBody` 千行游标分批流式写出（前置索引溢出探测 `X-Export-Truncated`），消除大导出堆内存 OOM；V23 新增 `lf_click_log (link_id, clicked_at, ip)` 覆盖索引与 `lf_webhook_delivery (endpoint_id, id)` 索引，保留并明确 `lf_click_daily` 的异步对账角色并清理无用 `selectRange`。
  - **核心服务拆分与优雅停机**：将原 1,614 行 `ShortLinkService` 拆分为 `ShortLinkCrudService`（含 `@PreDestroy` 延迟清理池优雅关闭）、`RedirectResolutionService`、`LinkRoutingVersionService` 与 `LinkBulkImportService`，原类保留为 120 行薄门面。
  - **安全门禁效能与深度边界补全**：`BloomAdminController` 收紧为租户 `ADMIN` JWT + 平台 `X-Admin-Token` 常量时间比对（默认 fail-closed）；`PhishingPolicy.reload()` 基于不可变基础配置与当前文件重建修复删行不生效，`TargetPolicy.matchesAny()` 优化为 `O(labels)` 后缀查表并清理死配置 `reject-userinfo`；Webhook SSRF 补齐 SIIT / NAT64 / Teredo / Discard / Documentation 6 类 IPv6 保留段并修复 `PinnedHttpSender` IPv6 `[...]` 字面量匹配；`SessionService.startSession()` 在用户行锁内复核 `token_version` 与 `password_hash`，关闭登录验密到建会话并发窗口。
- **核心链路加固（2026-12，Flyway V22）**：修复跳转热路径 Bloom/空值缓存检查顺序并引入不可变版本快照本地 L1 缓存（同机 Linux 验证热路径 `lf_link_version` 查库降至 `0/500`）；修复 Bloom 重建竞态与非法解锁 Cookie 500；收紧 API Key 对 `/api/auth/logout-all` 与 `/api/auth/change-password` 的越权访问；加固 `X-Forwarded-For` 右侧解析与长度钳制；为列表分页与对账查询补充复合索引（Flyway V22）及对账时间窗口上限。
- **单条建链 MySQL 事务幂等（2026-12）**：通过 Flyway V21 将单条建链幂等结果与短链及初始版本纳入同一 MySQL 事务，Redis 停服时仍可稳定重放。
- **版本化投放、对账与 RabbitMQ 4.4.1 升级（2026-12）**：引入 `lf_link_version` 快照、草稿预览、版本回滚、点击按版本归因、独立事件对账脚本、Chromium 端到端回归与同机 Linux 性能对照。
- **会话安全、动态路由与开放能力（2026-11）**：落地 Access/Refresh 原子轮换、租户邀请与 RBAC、动态条件路由、A/B 卡方适用性门控、SSRF 钉死 Webhook 与 Prometheus/Grafana SLO 监控栈。

> 详细历史迭代记录见 [CHANGELOG](../reference/changelog.md)；完整阶段测试与验收日志归档于 [`docs/study/source-learning/2027-spring-review/development-plan.md`](../study/source-learning/2027-spring-review/development-plan.md#交付状态与合并验证)。
