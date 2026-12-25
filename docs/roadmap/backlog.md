# LinkForge 路线图与待办（Backlog）

本页记录 LinkForge 后续工程与扩展性优化计划（P2/P3）、已登记但未排期的功能演进项，以及当前明确不做（Non-Goals）的边界。历史阶段交付与验收记录见 [变更日志](../reference/changelog.md) 与 [性能对照报告](../benchmarks/redirect-benchmark.md)。

## 后续优化计划（P2）

在完成核心链路加固后，后续工程与可扩展性优化按优先级分为三档推进：

### 高优先级（P2-A · 吞吐与安全收口）

| 序号 | 领域 | 优化项 | 目标与预期收益 |
|------|------|--------|----------------|
| 1 | **异步管道吞吐** | `ClickOutboxRelay` 解除单周期 1 批（50 events/s）上限 | 将单轮次单批拉取改为有界循环排空（`while` 连续拉取直至空批或达到单周期最大轮次），消除突发点击流量下的 Outbox 人工吞吐天花板 |
| 2 | **运维安全边界** | `BloomAdminController`（`POST /api/admin/bloom/rebuild`）收紧为平台级运维凭证/角色 | 不再对任意自助注册租户的 `ADMIN` 开放全局 Bloom 重建，避免跨租户触发全局全表扫描与内存重建 |
| 3 | **安全门禁效能与配置卫生** | `PhishingPolicy.reload()` 改为基于原始配置重建，优化 `TargetPolicy.matchesAny()` 查找复杂度并清理死配置 | 修复配置文件删行后重载不生效的问题；将 `TargetPolicy.matchesAny()` 从 `O(N)` 全量扫描优化为按域名后缀逐级 `HashSet` 查表 `O(labels)`；清理未使用的 `reject-userinfo` 死配置 |
| 4 | **导出内存安全** | `ClickStatsService.exportClicks()` 改为 `StreamingResponseBody` 流式导出 | 按批分页流式写出 CSV 响应，消除单次 10 万行全量堆内存 `StringBuilder` 拼接带来的 OOM 风险 |

### 中优先级（P2-B · 架构可维护性与多实例扩展）

| 序号 | 领域 | 优化项 | 目标与预期收益 |
|------|------|--------|----------------|
| 5 | **服务拆分与生命周期** | 拆分 `ShortLinkService`（1,565 行）并补齐后台线程池优雅关闭 | 按职责拆分为 `ShortLinkCrudService`、`RedirectResolutionService`、`LinkRoutingVersionService`、`LinkBulkImportService`；为后台延迟清理线程池补充 `@PreDestroy` 优雅停机 |
| 6 | **多实例协调与并发投递** | `OutboxMapper` 与 `WebhookDeliveryMapper` 升级为 `FOR UPDATE SKIP LOCKED` / 租约认领，并为 Webhook 引入有界并发池 | 消除多实例部署下的重复投递与失败重试 N 倍消耗；通过有界并发工作池消除慢/超时下游引发的跨租户 Webhook 队头阻塞 |
| 7 | **统计存储与 UV 扩展** | 评估清理或复用“只写不读”的 `lf_click_daily` 表，优化 UV 索引与高基数演进 | 评估下线或复用 `lf_click_daily`（若清理需同步更新 3 个故障/对账演练脚本）；为 `lf_click_log` 增补 `(link_id, clicked_at, ip)` 覆盖索引，并规划高基数场景下的 Redis HyperLogLog UV 演进方案 |
| 8 | **SSRF 与鉴权边界补全** | 补齐特殊 IPv6 保留段、修复 `PinnedDnsResolver` 字面量处理并补齐投递索引与登录并发窗口 | Webhook SSRF 补充拦截 `64:ff9b:1::/48`、`2001::/32`、`::ffff:0:0:0/96` 等特殊 IPv6 保留段；修复 `PinnedDnsResolver` 对 IPv6 字面量方括号 `[...]` 的处理；补充 `lf_webhook_delivery(endpoint_id, id)` 索引；收紧登录验密与建会话之间的并发窗口 |

### 低优先级（P3 · 可观测与细碎边界卫生）

| 序号 | 领域 | 优化项 | 目标与预期收益 |
|------|------|--------|----------------|
| 9 | **可观测与边界细节** | 补齐 `HttpUriTagAllowList` 路径白名单并修复多处细碎一致性边界 | 补齐 `HttpUriTagAllowList` 遗漏的约 18 个接口路径（消除 Prometheus `uri="UNKNOWN"` 折叠）；修复 `WebhookService` 密钥掩码切片；统一点击统计与 API Key 配额时区口径；补齐密码短链 `unlock()` 密码 `.trim()` 与固定窗口限流的原子性及降级指标 |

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

- **核心链路加固（2026-12）**：修复跳转热路径 Bloom/空值缓存检查顺序并引入不可变版本快照本地 L1 缓存；修复 Bloom 重建竞态与非法解锁 Cookie 500；收紧 API Key 对 `/api/auth/logout-all` 与 `/api/auth/change-password` 的越权访问；加固 `X-Forwarded-For` 右侧解析与长度钳制；为列表分页与对账查询补充复合索引（Flyway V22）及对账时间窗口上限。
- **单条建链 MySQL 事务幂等（2026-12）**：通过 Flyway V21 将单条建链幂等结果与短链及初始版本纳入同一 MySQL 事务，Redis 停服时仍可稳定重放。
- **版本化投放、对账与 RabbitMQ 4.4.1 升级（2026-12）**：引入 `lf_link_version` 快照、草稿预览、版本回滚、点击按版本归因、独立事件对账脚本、Chromium 端到端回归与同机 Linux 性能对照。
- **会话安全、动态路由与开放能力（2026-11）**：落地 Access/Refresh 原子轮换、租户邀请与 RBAC、动态条件路由、A/B 卡方适用性门控、SSRF 钉死 Webhook 与 Prometheus/Grafana SLO 监控栈。

> 详细历史迭代记录见 [CHANGELOG](../reference/changelog.md)；完整阶段测试与验收日志归档于 [`docs/study/source-learning/2027-spring-review/development-plan.md`](../study/source-learning/2027-spring-review/development-plan.md#交付状态与合并验证)。
