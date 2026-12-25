# LinkForge 简历素材与面试防线

> 本页为面向 2027 春招 Java 后端实习投递整理的项目素材与面试防线，所有表述均与当前仓库代码、Flyway V1–V23 迁移、CI 回归及压测实测保持一致。

---

## 2027 春招投递短版

**LinkForge｜多租户短链投放与点击分析系统**　Java 17 / Spring Boot 3 / MySQL 8 / Redis 7 / RabbitMQ 4.4 / Prometheus + Grafana

- **版本化投放与一致性读路径**：设计短链规则草稿预览、乐观锁发布与安全回滚（`lf_link_version` 不可变快照），并将原 1,614 行核心服务拆分为 CRUD / 跳转解析 / 路由版本 / 批量导入 4 个独立服务；跳转热路径依次执行滑动窗口限流、Bloom 过滤与空值缓存短路、MySQL 主库权威状态读取及不可变 `(linkId, linkVersion)` 本地 L1 + SingleFlight 合并加载，在同机 Linux（2 CPU / 1 GiB，并发 10）验证中将热路径 `lf_link_version` 查库从每 500 请求 `217–254` 次降至 **`0` 次**（HEAD `293.2 req/s` / P95 `64.5ms`，默认 GET `231.3 req/s` / P95 `72.6ms`，1500/1500 零错）。
- **多实例 Outbox 点击管道与流式导出**：点击明细与 Outbox 同事务落库，Outbox/Webhook Relay 均采用 `FOR UPDATE SKIP LOCKED` 短事务租约认领（V23），分别实现有界多批排空（解除单周期单批上限）与有界并发投递（消除慢下游跨租户队头阻塞）；消费端按 `eventId` 唯一索引幂等更新多维与版本归因统计，原始点击 10 万行 CSV 导出改为 `StreamingResponseBody` 千行游标流式写出并配 V23 UV 覆盖索引；独立事件对账脚本与 RabbitMQ `3.13.7 → 4.2.9 → 4.4.1` 冷恢复演练全链路闭环。
- **事务建链幂等与纵深安全防线**：单条建链幂等结果与短链及初始版本同 MySQL 事务提交（Redis 停服仍可重放，同键异体 409）；基于 Redis ZSET + Lua（Redis `TIME`）实现全入口精确滑动窗口限流；落地 Access/Refresh 原子轮换、登录用户行锁内 `token_version` + `password_hash` 二次复核关闭 TOCTOU 窗口、JWT-only 敏感接口与平台 `X-Admin-Token` 运维门禁、右侧可信 `X-Forwarded-For` 校验、Apache HttpClient 5 自定义 `DnsResolver` + 6 类 IPv6 保留段拦截封堵 Webhook DNS Rebinding SSRF。
- **工程化质量与可观测性**：构建覆盖单元测试 + Testcontainers（MySQL/Redis/RabbitMQ）集成测试 + Node API 契约 + Playwright/Chromium 真实浏览器回归的 CI 流水线；搭建令牌守卫 Prometheus + Grafana SLO 看板、覆盖 `PENDING+PROCESSING` 的最老积压告警，并完成同机 Linux 交替压测对照与三段故障隔离演练（Redis 停服 / Webhook 5xx / MySQL 只读下主链路 302 均 fail-open）。

---

## 模块级展开要点（供按需扩充简历或口述）

- **多租户认证与 RBAC**：Access Token（1h，含 `token_version`）+ Refresh Token（30d，SHA-256 存储、单次原子轮换、超宽限重用即整族撤销）；登录 IP + 账号双桶限流且失败路径恒走一次 BCrypt 防时序枚举，登录建会话前在用户行锁内复核活跃状态、`token_version` 与 `password_hash` 关闭并发 TOCTOU 窗口；敏感会话接口（`/api/auth/logout-all`、`/api/auth/change-password`）严格限定 JWT（`ROLE_USER`），全局 Bloom 重建额外要求平台 `X-Admin-Token` 常量时间校验（fail-closed）；租户一次性邀请、`ADMIN`/`MEMBER` 角色管理、租户行锁保护最后一名 `ADMIN`、管理员重置密码同事务撤销全部 API Key 并触发强制改密拦截；认证存储故障时过滤器稳定返回 `503`。
- **短链生命周期与动态 A/B 路由**：将原 1,614 行 `ShortLinkService` 拆分为 `ShortLinkCrudService`（含 `@PreDestroy` 延迟清理池优雅停机）、`RedirectResolutionService`、`LinkRoutingVersionService`、`LinkBulkImportService` 与 120 行薄门面；区分大小写短码（`utf8mb4_0900_bin`）+ 唯一索引冲突重试；标签规范化存储与关键词检索（租户+创建者复合索引）；单链支持 ≤10 条加权变体与动态条件规则（设备/OS/语言/跨午夜按开窗日归属时间窗），门禁与密码校验后收窄候选并抽签；A/B 卡方拟合优度诊断自带适用性门控（条件路由或窗口内配置变更返回 `NOT_APPLICABLE` + 理由码，不输出失真结论）；自研 RFC4180 批量 CSV 导入（同步 ≤100 行、部分成功返回文件行号与原因、专用限流、Redis 租约幂等）及基于 `StreamingResponseBody` 千行分批流式写出的 10 万行防公式注入 CSV 导出（配合 V23 UV 覆盖索引）。
- **热路径缓存与多实例同步**：Guava Bloom 过滤器采用后台灌注 + 并发写暂存 + 原子替换避免重建期假阴性 404；跨实例通过 Redis pub/sub 广播新码 `put` 与缓存失效，本地 L1 缓存不可变 `(linkId, linkVersion)` 路由快照将热跳转 `lf_link_version` 查库从 `217–254/500` 压至 `0/500`，冷未命中由 `SingleFlight` 合并回源。
- **开放集成与安全门禁**：`USER`/`TENANT` 双 Scope API Key（SHA-256 存储 + 分钟滑窗/自然日双配额）；HMAC + AES-256-GCM 加密 Webhook（`FOR UPDATE SKIP LOCKED` 租约 + 有界并发池 + 单调 `flush_seq` 单事务聚合摘要 + 自定义 `DnsResolver` 钉死解析 IP、IPv6 `[...]` 字面量修复与 6 类 IPv6 保留段 SSRF 拦截）；BCrypt 密码短链（先两级限流再 BCrypt，HMAC Cookie 绑定密码版本、非法 Base64 安全拒绝不 500）；本地域名名单门禁（`O(labels)` 后缀查表 + 基于基础配置重建热加载修复删行不生效 + 可选 URLhaus 定时同步，跳转热路径零外呼）；ZXing 二维码与短时 HMAC 签名分享。
- **可靠验证与实测依据**：
  - 同机 Linux 跳转性能对照（含 P95/P99、有效吞吐、SQL 计数、Hikari 等待与慢库回源放大）：[redirect-benchmark.md](../../benchmarks/redirect-benchmark.md#linux-同机跳转对照)
  - 并发编辑/停用/回滚与双实例跳转验收：[batch-2-evidence.md](../source-learning/2027-spring-review/batch-2-evidence.md)
  - 独立事件对账与 Chromium 浏览器回归：[batch-3-evidence.md](../source-learning/2027-spring-review/batch-3-evidence.md)
  - 双 Relay 故障演练与积压告警：[batch-4-evidence.md](../source-learning/2027-spring-review/batch-4-evidence.md)
  - RabbitMQ 4.4.1 升级冷恢复与 Linux 走查：[batch-5-evidence.md](../source-learning/2027-spring-review/batch-5-evidence.md)
  - 单条建链 MySQL 事务幂等与 Redis 停服验证：[p2-create-idempotency-evidence.md](../source-learning/2027-spring-review/p2-create-idempotency-evidence.md)

---

## 简历与口述口径约束（防夸大）

- **压测数字必须带环境与负载**：引用 Linux 同机对照时说清容器限额（2 CPU / 1 GiB）、并发度（10）、样本数与正确率；引用早期 Windows 写入分解（13→276 QPS）时明确说明那是 2026-10-24 Windows/WSL2 卷路径对照，用于解释同步写库占比，而非当前生产上限。不写无依据的“万级 QPS”。
- **如实说明工程边界**：不做 Geo 地区分流、不做自定义域名与公网云集群、不做独立 SPA、Webhook 暂未加出口代理/端口白名单、CSV 批量导入不宣称进程中点崩溃的严格恰好一次（靠租约 TTL 后重试）、租户成员管理仅有后端 API 暂无控制台 UI。
- **不把测试/脚本混淆**：本地冒烟脚本、故障演练脚本、Maven `mvn verify`（含 Testcontainers）与 CI Playwright Chromium 回归各自验证不同层面，口述时按实际执行记录说明。

---

## 高频面试追问速答（展开讲稿见 [`demo-talk.md`](demo-talk.md)）

| 高频追问 | 一句话精准回答 |
|----------|----------------|
| 为什么限流选滑动窗口日志而不是令牌桶？ | 用 Redis ZSET + Lua 配合 Redis `TIME` 消除多实例时钟漂移，精确计数且只有放行请求占位，429 可精确计算 `Retry-After`；代价是每键内存上界为窗口内最大放行数，适合分钟级入口。 |
| 跳转为什么在 Bloom/空值缓存之后仍查一次 MySQL 主记录？ | 优先保证停用、过期、密码变更与版本切换的强实时生效，避免旧缓存放行已停用/违规链接；不可变 `(linkId, linkVersion)` 路由快照走 Caffeine L1 + SingleFlight 缓存，消除热跳转对快照表的重复查询。 |
| Bloom 过滤器如何避免多实例漏码与重建期误杀？ | 建链通过 Redis pub/sub 广播 `put`，并有 24 小时定时/手动重建；重建在后台完整灌注并暂存并发新增短码后才原子替换引用，消除重建窗口内的假阴性 404。 |
| Outbox 和直接双写 DB+MQ 差在哪？多实例怎么防重复扫表？ | 点击明细与 `lf_outbox` 同事务提交，热路径不直连 MQ；Relay 用 `FOR UPDATE SKIP LOCKED` 短事务认领租约并在单轮内有界多批排空，仅在收到 RabbitMQ Publisher Confirm 且未触发 Mandatory Return 时以 `PROCESSING` 条件更新标 `SENT`，消费端用 `lf_consumed_event` 唯一键保证至少一次投递下的精确单次聚合。 |
| Reconciler 会不会把大表拖垮？ | 仅在同步写开启时作为安全网运行，已增加可配置回看窗口（默认 7 天）和 `(event_id, clicked_at, id)` 复合索引，按索引有序扫描小批次，不做全表扫描。 |
| Redis 停服时单条建链幂等与限流怎么表现？ | 单条建链幂等已随 V21 落库 MySQL 同事务，Redis 停服仍可准确重放原响应（同键异体 409）；限流与 Redis L2/空值缓存走显式 fail-open 并上报指标，保障 302 主链路不中断。 |
| 密码短链为什么先限流再做 BCrypt 校验？ | BCrypt 单次计算耗时数十毫秒，若先验密再限流易被并发请求打成 CPU DoS；通过同 IP+码与同码总量两级限流前置防护，且畸形解锁 Cookie 直接返回失败不抛 500。 |
| Webhook 的 DNS Rebinding SSRF 怎么防？还缺什么？ | 使用 Apache HttpClient 5 + 自定义 `DnsResolver`，每次发送只解析一次 DNS、校验全部解析 IP 拒绝私网/环回/元数据/CGNAT/ULA 及 SIIT/NAT64/Teredo/Discard/Documentation IPv6 保留段（兼容 `[...]` IPv6 字面量）后只向已校验 IP 建连，同时保留原 Host/SNI/TLS 证书校验并禁止跟随重定向；出口代理隔离与端口白名单留待公网部署补齐。 |
| 为什么配置 `trustXff=true` 时取 `X-Forwarded-For` 最右侧而不是最左侧？ | 最左侧是客户端可随意伪造的入站头，最右侧才是最近一层可信反代追加的真实对端 IP；同时校验 IP 字面量合法性并钳制长度 ≤64，防止限流绕过和数据库 `VARCHAR(64)` 溢出。 |
| A/B 报告什么时候返回 `NOT_APPLICABLE`？ | 当链路启用了条件路由（`matchRule`）、窗口内替换过变体配置（含孤儿历史桶）、配置历史早于窗口不可证或变体不足两条时，直接拒绝拟合并返回理由码，避免输出误导结论。 |
| 点击写库失败（如 MySQL 只读）会不会把 302 变成 500？ | 不会。`recordClick` 在事务外调用点捕获 `DataAccessException`，事务干净回滚后递增 `linkforge.click.record.failopen` 指标，主链路照常返回已确定的 302。 |
| 为什么批量 CSV 导入做同步而不是异步队列？ | 面向 ≤100 行场景，运营方和演示端希望即时拿到精确到文件行号的成功/失败明细；逐行复用单链创建事务且部分成功，结构性错误整单 400 前置拒绝，独立 import 限流不挤占单链创建配额。 |
