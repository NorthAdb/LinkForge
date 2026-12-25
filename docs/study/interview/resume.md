# LinkForge 简历素材与面试防线

> 本页为面向 2027 春招 Java 后端实习投递整理的项目素材与面试防线，所有表述均与当前仓库代码、Flyway V1–V22 迁移、CI 回归及压测实测保持一致。

---

## 2027 春招投递短版

**LinkForge｜多租户短链投放与点击分析系统**　Java 17 / Spring Boot 3 / MySQL 8 / Redis 7 / RabbitMQ 4.4 / Prometheus + Grafana

- **版本化投放与一致性读路径**：设计短链规则草稿预览、乐观锁发布与安全回滚（`lf_link_version` 不可变快照）；跳转热路径依次执行滑动窗口限流、Bloom 过滤与空值缓存短路、MySQL 主库权威状态读取及不可变 `(linkId, linkVersion)` 本地 L1 + SingleFlight 合并加载，兼顾停用/过期实时生效与高并发读性能，并用固定交错 HTTP 回归与双实例演练验证并发停用与版本边界。
- **事务性 Outbox 点击管道与独立对账**：点击明细与 Outbox 在同一 MySQL 事务落库，Relay 通过 RabbitMQ Publisher Confirm + Mandatory Return 保证可靠投递，消费端按 `eventId` 唯一索引幂等更新多维与版本归因统计，Reconciler 结合复合索引与有界时间窗口兜底；编写独立事件对账脚本（`reconcile-clicks.mjs`）并在隔离 Linux 复演双 Relay 重复投递、断 MQ 恢复与 RabbitMQ `3.13.7 → 4.2.9 → 4.4.1` 升级冷恢复。
- **事务建链幂等与安全防线**：将单条建链幂等结果与短链及初始版本纳入同一 MySQL 事务（含请求指纹防同键异体 409），Redis 停服时仍可稳定重放；基于 Redis ZSET + Lua（Redis `TIME` 时钟）实现全入口精确滑动窗口限流；基于 Access/Refresh 原子轮换、JWT-only 敏感接口隔离、右侧可信 `X-Forwarded-For` 校验及 Apache HttpClient 5 自定义 `DnsResolver` 封堵 Webhook DNS Rebinding SSRF。
- **工程化质量与可观测性**：构建覆盖单元测试 + Testcontainers（MySQL/Redis/RabbitMQ）集成测试 + Node API 契约 + Playwright/Chromium 真实浏览器回归的 CI 流水线；搭建令牌守卫 Prometheus + Grafana SLO 看板、积压最老年龄告警，并完成同机 Linux 交替压测对照与三段故障隔离演练（Redis 停服 / Webhook 5xx / MySQL 只读下主链路 302 均 fail-open）。

---

## 模块级展开要点（供按需扩充简历或口述）

- **多租户认证与 RBAC**：Access Token（1h，含 `token_version`）+ Refresh Token（30d，SHA-256 存储、单次原子轮换、超宽限重用即整族撤销）；登录 IP + 账号双桶限流且失败路径恒走一次 BCrypt 防时序枚举；敏感会话接口（`/api/auth/logout-all`、`/api/auth/change-password`）严格限定 JWT（`ROLE_USER`），API Key 无法越权调用；租户一次性邀请、`ADMIN`/`MEMBER` 角色管理、租户行锁保护最后一名 `ADMIN`、管理员重置密码同事务撤销全部 API Key 并触发强制改密拦截；认证存储故障时过滤器稳定返回 `503`。
- **短链生命周期与动态 A/B 路由**：区分大小写短码（`utf8mb4_0900_bin`）+ 唯一索引冲突重试；标签规范化存储与关键词检索（租户+创建者复合索引）；单链支持 ≤10 条加权变体与动态条件规则（设备/OS/语言/跨午夜按开窗日归属时间窗），门禁与密码校验后收窄候选并抽签；A/B 卡方拟合优度诊断自带适用性门控（条件路由或窗口内配置变更返回 `NOT_APPLICABLE` + 理由码，不输出失真结论）；自研 RFC4180 批量 CSV 导入（同步 ≤100 行、部分成功返回文件行号与原因、专用限流、Redis 租约幂等）及防公式注入 CSV 导出。
- **热路径缓存与多实例同步**：Guava Bloom 过滤器采用后台灌注 + 并发写暂存 + 原子替换避免重建期假阴性 404；跨实例通过 Redis pub/sub 广播新码 `put` 与缓存失效，本地 L1 缓存不可变 `(linkId, linkVersion)` 路由快照消除重复查库，冷未命中由 `SingleFlight` 合并回源。
- **开放集成与安全门禁**：`USER`/`TENANT` 双 Scope API Key（SHA-256 存储 + 分钟滑窗/自然日双配额）；HMAC + AES-256-GCM 加密 Webhook（支持逐次与单调 `flush_seq` 单事务聚合摘要 + 自定义 `DnsResolver` 钉死解析 IP 防 DNS Rebinding）；BCrypt 密码短链（先两级限流再 BCrypt，HMAC Cookie 绑定密码版本、非法 Base64 安全拒绝不 500）；本地域名名单门禁（BLOCK/WARN + 可选 URLhaus 定时同步，跳转热路径零外呼）；ZXing 二维码与短时 HMAC 签名分享。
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
| Outbox 和直接双写 DB+MQ 差在哪？ | 点击明细与 `lf_outbox` 同事务提交，热路径不直连 MQ；Relay 需收到 RabbitMQ Publisher Confirm 且未触发 Mandatory Return 才标 `SENT`，消费端用 `lf_consumed_event` 唯一键保证至少一次投递下的精确单次聚合。 |
| Reconciler 会不会把大表拖垮？ | 仅在同步写开启时作为安全网运行，已增加可配置回看窗口（默认 7 天）和 `(event_id, clicked_at, id)` 复合索引，按索引有序扫描小批次，不做全表扫描。 |
| Redis 停服时单条建链幂等与限流怎么表现？ | 单条建链幂等已随 V21 落库 MySQL 同事务，Redis 停服仍可准确重放原响应（同键异体 409）；限流与 Redis L2/空值缓存走显式 fail-open 并上报指标，保障 302 主链路不中断。 |
| 密码短链为什么先限流再做 BCrypt 校验？ | BCrypt 单次计算耗时数十毫秒，若先验密再限流易被并发请求打成 CPU DoS；通过同 IP+码与同码总量两级限流前置防护，且畸形解锁 Cookie 直接返回失败不抛 500。 |
| Webhook 的 DNS Rebinding SSRF 怎么防？还缺什么？ | 使用 Apache HttpClient 5 + 自定义 `DnsResolver`，每次发送只解析一次 DNS、校验全部解析 IP 拒绝私网/环回/元数据/CGNAT/ULA 后只向已校验 IP 建连，同时保留原 Host/SNI/TLS 证书校验并禁止跟随重定向；出口代理隔离与端口白名单留待公网部署补齐。 |
| 为什么配置 `trustXff=true` 时取 `X-Forwarded-For` 最右侧而不是最左侧？ | 最左侧是客户端可随意伪造的入站头，最右侧才是最近一层可信反代追加的真实对端 IP；同时校验 IP 字面量合法性并钳制长度 ≤64，防止限流绕过和数据库 `VARCHAR(64)` 溢出。 |
| A/B 报告什么时候返回 `NOT_APPLICABLE`？ | 当链路启用了条件路由（`matchRule`）、窗口内替换过变体配置（含孤儿历史桶）、配置历史早于窗口不可证或变体不足两条时，直接拒绝拟合并返回理由码，避免输出误导结论。 |
| 点击写库失败（如 MySQL 只读）会不会把 302 变成 500？ | 不会。`recordClick` 在事务外调用点捕获 `DataAccessException`，事务干净回滚后递增 `linkforge.click.record.failopen` 指标，主链路照常返回已确定的 302。 |
| 为什么批量 CSV 导入做同步而不是异步队列？ | 面向 ≤100 行场景，运营方和演示端希望即时拿到精确到文件行号的成功/失败明细；逐行复用单链创建事务且部分成功，结构性错误整单 400 前置拒绝，独立 import 限流不挤占单链创建配额。 |
