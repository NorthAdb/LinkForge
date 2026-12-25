# LinkForge 简历写法与高频追问防线

> 面向 **2027 春招 Java 后端实习** 投递。所有数字与机制均与 `v3.1.0` 代码、Flyway V1–V23 迁移、CI 回归及 Linux 同机压测严格一致。

---

## 一、A4 一页简历即插即用版（推荐直接粘贴，约 320 字）

> 简历的黄金原则：**每一行只抛 1–2 个高价值“钩子”，绝不堆砌自己讲不透的名词**，留出空间让面试官顺着你的主线往下深挖。

**LinkForge｜多租户短链投放与点击分析平台**（个人项目 · `v3.1.0`）
*技术栈：Java 17 · Spring Boot 3 · MySQL 8 · Redis 7 · RabbitMQ 4.4 · MyBatis-Plus · Prometheus / Grafana*

- **版本化投放与低延迟一致性读路径**：设计短链不可变路由快照与 `expectedVersion` 乐观锁防并发覆写，拆分 CRUD / 跳转解析 / 版本路由 / 批量导入 4 个独立服务；跳转热路径串联 Redis Lua 滑窗限流、双缓冲无锁重建 Bloom、空值缓存、主库状态读与不可变 `(linkId, linkVersion)` Caffeine L1 + `SingleFlight`，同机 Linux 压测（2C1G，c=10）将热路径快照查库从 `217–254` 次/500 req 降至 **`0`**，吞吐提升 `3.5%–5.3%`（HEAD `293 req/s` / P95 `64.5ms`）。
- **多实例 Outbox 点击管道与大导出优化**：点击明细与 `lf_outbox` 同事务落库实现热路径零 MQ I/O；Outbox 与 Webhook Relay 均采用 **`FOR UPDATE SKIP LOCKED` 短事务租约**，实现多实例互斥认领、有界多批排空与并发投递；结合 Publisher Confirm/Return 与消费端 `eventId` 唯一键保证精确单次聚合；10 万行点击 CSV 导出改为 `StreamingResponseBody` 千行游标流式写出并配覆盖索引消除 OOM。
- **事务级幂等与纵深安全防线**：单条建链幂等随短链同 MySQL 事务提交（Redis 停服仍可重放，同键异体 `409`）；实现 Access/Refresh 原子轮换与泄露撤族、登录行锁复核 `token_version`/`password_hash` 防 TOCTOU、JWT-only 敏感接口与右侧可信 XFF 校验；基于 Apache HttpClient 5 自定义 `DnsResolver` + IPv6 保留段拦截封堵 Webhook DNS Rebinding SSRF。
- **工程化质量与混沌可观测验证**：沉淀 600+ 单元与 Testcontainers（MySQL/Redis/RabbitMQ）集成测试、Playwright 浏览器回归与 4 项 CI 故障演练（双 Relay 竞态 / 独立对账 / MQ 跨版冷恢复）；搭建令牌守卫 Prometheus + Grafana SLO 看板与最老积压告警，验证 Redis 停服、MySQL 只读与 Webhook 5xx 下主链路 302 均 fail-open。

---

## 二、按目标岗位微调建议

- **投偏高并发 / 中间件团队**（如电商、网关、基础架构）：保留第 1、2 条全部细节，第 3 条可精简为“MySQL 同事务建链幂等 + Redis Lua 滑窗/固定窗原子限流 + Webhook DNS Pinning SSRF”，把篇幅留给压测数据与故障隔离。
- **投偏业务后端 / SaaS / 中台团队**：突出多租户 RBAC（行锁防并发降级最后一名 `ADMIN`、一次性邀请、强制改密连带吊销 API Key）、版本草稿预览与安全回滚、以及流式 10 万行导出。
- **如果简历篇幅极紧（只能放 3 条）**：将第 4 条的“600+ 测试 + 故障演练 fail-open”浓缩成 1 句话并入第 1 条或项目简介行。

---

## 三、口述与简历红线（防夸大）

- **压测数字必带前提**：引用 Linux 同机对照时说清容器限额（`2 CPU / 1 GiB`）、并发 `10`、每组 `1500` 有效请求与 `0%` 错误率；绝不报无依据的“万级 QPS”。若提及早期 Windows 13→276 QPS，明确说明那是 WSL2 卷同步写占比分解实验，不是生产上限。
- **主动诚实声明边界**：不做 Geo 地区分流、自定义域名、独立前端 SPA、Spring Cloud 微服务拆分、Webhook 出口代理与端口白名单；CSV 批量导入不宣称进程中点崩溃的严格恰好一次（靠租约 TTL 后重试）。
- **分清验证层级**：单元测试（Surefire）、真实容器集成测试（Testcontainers Failsafe）、CI 故障演练（`dual-relay` / `click-reconciliation` / `rabbit-migration`）与浏览器回归各自验证不同层面，口述不混为一谈。

---

## 四、12 道高频追问一句话速答（展开连环追问见 [`demo-talk.md`](demo-talk.md)）

| 高频追问 | 一句话精准回答 |
| :--- | :--- |
| 为什么限流选滑动窗口日志而不是令牌桶？ | Redis ZSET + Lua 配合 Redis `TIME` 消除多实例时钟漂移，精确计数且仅放行请求占位，429 可精确算 `Retry-After`；代价是每键内存上界为窗口放行数，适配分钟级入口。 |
| 跳转为什么在 Bloom/空值缓存后仍查一次 MySQL 主记录？ | 优先保证停用、过期、改密与版本切换毫秒级生效，绝不放行已停用/违规链；不可变 `(linkId, linkVersion)` 路由快照走 Caffeine L1 + SingleFlight，消除热路径对快照表的重复查询。 |
| Bloom 过滤器如何避免多实例漏码与重建期误杀？ | 新建短码经 Redis pub/sub 广播 `put`，并有 24h 定时/手动重建；重建先在后台完整灌注并暂存并发写入的新码，再原子替换引用，消除重建窗口假阴性 404。 |
| Outbox 和直接双写 DB+MQ 差在哪？多实例怎么防重？ | 点击与 `lf_outbox` 同事务提交，热路径零 MQ I/O；Relay 用 `FOR UPDATE SKIP LOCKED` 短事务认领租约并有界多批排空，收齐 Confirm 且无 Return 才标 `SENT`；消费端凭 `lf_consumed_event` 唯一键保证精确单次聚合。 |
| Reconciler 会不会把大表拖垮？ | 仅同步写开启时作兜底安全网运行，限定默认 7 天回看窗口并走 V22 复合索引 `(event_id, clicked_at, id)` 有序扫小批次，绝不全表扫描。 |
| Redis 停服时建链幂等与限流怎么表现？ | 单条建链幂等在 MySQL 同事务落库（V21），Redis 停服仍可准确重放（同键异体 409）；限流与空值/L2 缓存显式 fail-open 并记指标，保障 302 主链路不中断。 |
| 密码短链为什么先限流再做 BCrypt 校验？ | BCrypt 单次耗时数十毫秒，先验密易被并发打成 CPU DoS；先走 IP+码与同码总量两级限流，且畸形解锁 Cookie 捕获 `IllegalArgumentException` 安全拒绝不报 500。 |
| Webhook 的 DNS Rebinding SSRF 怎么防？还缺什么？ | Apache HttpClient 5 + 自定义 `DnsResolver` 单次解析、全 IP 校验拒绝私网/环回/元数据/CGNAT/ULA 及 6 类 IPv6 保留段（兼容 `[...]` 字面量）后只连已校验 IP，保留 Host/SNI/TLS 校验且禁重定向；出口代理与端口白名单留待公网部署补齐。 |
| 为什么 `trustXff=true` 取 `X-Forwarded-For` 最右侧？ | 最左侧客户端可任意伪造，最右侧才是最近一层可信反代追加的真实对端 IP；同时无 DNS 校验 IP 字面量合法性并限长 64 字符防库溢出。 |
| A/B 报告什么时候返回 `NOT_APPLICABLE`？ | 启用条件路由、窗口内改过变体配置（含孤儿桶）、配置历史早于窗口不可证或变体 <2 条时，直接拒绝拟合并返回理由码，不给误导结论。 |
| MySQL 只读导致点击写库失败会让 302 变 500 吗？ | 不会。`recordClick` 事务外捕获 `DataAccessException`，事务干净回滚并递增 `linkforge.click.record.failopen`，主链路照常返回 302。 |
| 为什么批量 CSV 导入做同步而不是异步队列？ | 面向 ≤100 行场景，运营方需即时拿到精确到文件行号的部分成功明细；结构性错误前置整单 400，逐行复用单链事务并配独立导入限流不挤占正常建链。 |

---

<details>
<summary>展开查看完整模块级素材与验收证据索引（供按需扩充）</summary>

- **多租户认证与 RBAC**：Access(1h，含 `token_version`) + Refresh(30d，SHA-256 存储、单次原子轮换、超宽限重用撤族)；登录 IP + 账号双桶限流且恒走一次 BCrypt 防时序枚举；登录建会话前在用户行锁内复核活跃状态、`token_version` 与 `password_hash` 关闭 TOCTOU；`/api/auth/logout-all` 与 `/api/auth/change-password` 严格限定 JWT；`/api/admin/bloom/rebuild` 叠加平台 `X-Admin-Token` 常量时间校验（fail-closed）；租户行锁保护最后一名 `ADMIN`；重置密码同事务吊销全部 API Key 并触发强制改密拦截；认证库故障稳定返回 `503`。
- **短链生命周期与动态路由**：`ShortLinkService` 拆分为 `ShortLinkCrudService`（`@PreDestroy` 关闭清理池）、`RedirectResolutionService`、`LinkRoutingVersionService`、`LinkBulkImportService`；`utf8mb4_0900_bin` 区分大小写短码 + 唯一索引防撞；≤10 变体 + 动态条件（设备/OS/语言/跨午夜开窗日时间窗）；A/B 卡方拟合优度 + Wilson 95% CI；自研 RFC4180 CSV 导入与 `StreamingResponseBody` 10 万行防公式注入流式导出 + V23 UV 覆盖索引。
- **实证与压测材料索引**：
  - [Linux 同机跳转性能对照（含 P0 前后 0 次快照查库对比）](../../benchmarks/redirect-benchmark.md#linux-同机跳转对照)
  - [并发编辑/停用/回滚验收](../source-learning/2027-spring-review/batch-2-evidence.md) · [独立对账与浏览器回归](../source-learning/2027-spring-review/batch-3-evidence.md)
  - [双 Relay 恢复与积压告警](../source-learning/2027-spring-review/batch-4-evidence.md) · [RabbitMQ 4.4.1 冷恢复](../source-learning/2027-spring-review/batch-5-evidence.md) · [建链事务幂等](../source-learning/2027-spring-review/p2-create-idempotency-evidence.md)

</details>
