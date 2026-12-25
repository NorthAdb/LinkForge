# 01 · 架构全景、启动装配与 Schema 演进

> **返回总览**：[00-全景学习地图与128题映射.md](00-全景学习地图与128题映射.md) ｜ **下一章**：[02-短链跳转热链路：限流、布隆、三级缓存与SingleFlight.md](02-短链跳转热链路：限流、布隆、三级缓存与SingleFlight.md)  
> **联动仓库产品文档**：[README.md](../../../README.md) ｜ [配置参考](../../reference/configuration.md) ｜ [变更日志](../../reference/changelog.md) ｜ [路线图与非目标](../../roadmap/backlog.md)  
> **本章串联基础题**：`Spring-01/02/03/04/07/08/10/11/12/16/17/18` · `MySQL-01/02/03/04/06/18` · `Redis-01` · `MQ-02` · `Net-18` · `Dist-01/03`

---

## 一、从全局俯瞰 LinkForge v3.1.0

![LinkForge v3.1.0 运行架构与核心边界](diagrams/01-system-architecture.svg)

> **交互原图**（支持点击每个模块查看对应源码行号与设计详解）：[01-system-architecture.html](diagrams/01-system-architecture.html)

LinkForge 是一个**多租户短链管理、动态路由与异步点击分析平台**，基于 **Java 17 + Spring Boot 3.3.5 + MyBatis-Plus 3.5.7 + MySQL 8 + Redis 7 + RabbitMQ 4.4.1 + Flyway + Micrometer/Prometheus** 构建，当前基线 `v3.1.0` 共计 **12 个顶层业务/基建包、161 个 Java 源文件、23 个 Flyway 迁移脚本（V1–V23）、2 段 Redis Lua 脚本、602 个自动化测试（53 个单测类 + 88 个 Testcontainers 集成测试类）**。

### 1.1 为什么选「高内聚模块化单体」而不是微服务？（联动 `Dist-03`、`MQ-02`）

面试官几乎必问：“为什么你没有上 Spring Cloud / Nacos / OpenFeign / ShardingSphere？”标准架构回答落在这三点：
1. **数据一致性的极低成本**：LinkForge 的核心写事务（建链 + 版本快照 + 同事务幂等；点击明细 + Outbox 入队；改密 + 撤族 + 吊销 API Key）全部落在**同一个 MySQL 本地 ACID 事务**里。拆成微服务只会把原本 1ms 的本地事务强行升级成分布式事务（`Dist-13`），白白增加网络延迟与运维故障面。
2. **包边界清晰，天然具备拆分演进条件**：源码严格按业务域分包，且短链域已把热路径（`RedirectResolutionService`）、写路径（`ShortLinkCrudService`）、版本域（`LinkRoutingVersionService`）与批量导入（`LinkBulkImportService`）彻底解耦；统计消费（`ClickEventConsumer`）与 Webhook 投递（`WebhookDeliveryRelay`）均通过表/队列异步通信。
3. **100x 扩容演进清晰**：当跳转 QPS 增长 100 倍时，只需把 `RedirectResolutionService` 拆成独立无状态只读/跳转集群，把 `ClickEventConsumer` + `WebhookDeliveryRelay` 拆成独立 Worker 集群，把 `lf_click_log` 从 MySQL 旁路流向 Kafka + ClickHouse 即可，**无需推翻现有领域模型**。

---

## 二、12 个顶层包全景代码地图

| 顶层包 | 文件数 | 核心职责 | 入口 / 代表源码 |
| :--- | :---: | :--- | :--- |
| `com.linkforge` | 1 | Spring Boot 主入口 | [LinkForgeApplication.java](../../../src/main/java/com/linkforge/LinkForgeApplication.java) |
| `config` | 6 | 集中配置、MyBatis-Plus 分页、RabbitMQ 拓扑、Redis 监听容器、定时任务池、OpenAPI | [LinkForgeProperties.java](../../../src/main/java/com/linkforge/config/LinkForgeProperties.java)、[RabbitMqConfig.java](../../../src/main/java/com/linkforge/config/RabbitMqConfig.java)、[SchedulingConfig.java](../../../src/main/java/com/linkforge/config/SchedulingConfig.java) |
| `common` | 10 | 统一响应 `ApiResponse`、全局异常处理 `GlobalExceptionHandler`、Redis Lua 限流器、可信 `ClientIps`、`CorrelationIdFilter` | [GlobalExceptionHandler.java](../../../src/main/java/com/linkforge/common/exception/GlobalExceptionHandler.java)、[RedisRateLimiter.java](../../../src/main/java/com/linkforge/common/ratelimit/RedisRateLimiter.java)、[ClientIps.java](../../../src/main/java/com/linkforge/common/util/ClientIps.java) |
| `security` | 9 | Spring Security 6 无状态过滤链、JWT/API Key/QR Share/Metrics 四重凭据过滤器与 `UserContext` | [SecurityConfig.java](../../../src/main/java/com/linkforge/security/SecurityConfig.java)、[JwtAuthFilter.java](../../../src/main/java/com/linkforge/security/JwtAuthFilter.java) |
| `auth` | 3 | Refresh Token 原子单次轮换、10s 宽限期、重用撤族、全局锁序登出与改密 | [SessionService.java](../../../src/main/java/com/linkforge/auth/SessionService.java) |
| `user` | 20 | 租户与账号注册/登录、一次性邀请、团队成员管理、最后一名 `ADMIN` 护栏 | [AuthService.java](../../../src/main/java/com/linkforge/user/service/AuthService.java)、[TeamService.java](../../../src/main/java/com/linkforge/user/service/TeamService.java) |
| `apikey` | 5 | `lfk_{8位}_{32位Base62}` SHA-256 落库、双 Scope（`USER`/`TENANT`）API Key 全生命周期 | [ApiKeyService.java](../../../src/main/java/com/linkforge/apikey/service/ApiKeyService.java) |
| `link` | 56 | **核心域**：跳转热路径、Bloom/L1/快照/SingleFlight、CRUD/幂等、版本预览/回滚、A/B 规则、CSV 导入、QR 物料、域名门禁 | [RedirectResolutionService.java](../../../src/main/java/com/linkforge/link/service/RedirectResolutionService.java)、[ShortLinkCrudService.java](../../../src/main/java/com/linkforge/link/service/ShortLinkCrudService.java) |
| `stats` | 29 | 同事务点击记账 + Outbox、SKIP LOCKED Relay、RabbitMQ 发布/消费、幂等聚合、RR 统计/流式 CSV、7 天对账 | [ClickRecordService.java](../../../src/main/java/com/linkforge/stats/service/ClickRecordService.java)、[ClickOutboxRelay.java](../../../src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java)、[ClickStatsService.java](../../../src/main/java/com/linkforge/stats/service/ClickStatsService.java) |
| `webhook` | 16 | 单租户端点、AES-256-GCM 密钥加密、聚合封窗 `flush_seq`、并发 Relay、HMAC 签名、SSRF/DNS Rebinding 钉死 | [WebhookDeliveryRelay.java](../../../src/main/java/com/linkforge/webhook/service/WebhookDeliveryRelay.java)、[PinnedHttpSender.java](../../../src/main/java/com/linkforge/webhook/support/PinnedHttpSender.java) |
| `observability` | 2 | Prometheus URI 白名单低基数守卫、Outbox/Webhook 积压离峰采样器 | [HttpUriTagAllowList.java](../../../src/main/java/com/linkforge/observability/HttpUriTagAllowList.java)、[BacklogGauges.java](../../../src/main/java/com/linkforge/observability/BacklogGauges.java) |
| `bootstrap` / `retention` | 2 | 默认引导租户/演示账号初始化、已投递 `SENT` 行 7 天定时清理 | [BootstrapDataLoader.java](../../../src/main/java/com/linkforge/bootstrap/BootstrapDataLoader.java)、[SentRowCleanup.java](../../../src/main/java/com/linkforge/retention/SentRowCleanup.java) |

---

## 三、Spring Boot 3 启动全流程与关键装配（联动 `Spring-01/02/03/07/08/10/11/12/16/17`）

沿着 `SpringApplication.run(LinkForgeApplication.class, args)` 走一遍，你会发现几乎所有 Spring Boot 3 核心扩展点都在本项目里用上了：

1. **配置绑定（`Spring-11`）**：[application.yml](../../../src/main/resources/application.yml) 通过环境变量注入默认值，并集中映射到 334 行的 `@ConfigurationProperties(prefix = "linkforge")` 类型安全配置类 [LinkForgeProperties.java](../../../src/main/java/com/linkforge/config/LinkForgeProperties.java)（包含 `jwt`、`rateLimit`、`shortLink`、`l1`、`bloom`、`singleFlight`、`mq`、`webhook`、`phishing`、`metrics`、`linkAccess` 等子域）。生产激活 `SPRING_PROFILES_ACTIVE=prod` 时自动收紧 Swagger、静态控制台、开放注册与引导账号（`Net-18`）。
2. **Schema 优先迁移（`Spring-18`）**：Spring Boot 自动装配 HikariCP 数据源后，**先执行 Flyway V1–V23 迁移**，确保全部表和索引就绪，再初始化业务 Bean。
3. **自动装配与精准覆盖（`Spring-10`、`Spring-16/17`）**：
   - [MybatisPlusConfig.java](../../../src/main/java/com/linkforge/config/MybatisPlusConfig.java)：注册 `PaginationInnerInterceptor(DbType.MYSQL)` 分页插件（**避坑 `Spring-17`**：实体启用 `@TableLogic` 逻辑删除，但手写 `@Select`/`@Update` 原生 SQL 时 MyBatis-Plus 不会自动补 `deleted = 0`，本项目在 `ShortLinkMapper`、`UserAccountMapper` 中全部显式书写！）。
   - [RedisConfig.java](../../../src/main/java/com/linkforge/config/RedisConfig.java)：装配 `RedisMessageListenerContainer` 作为 `SmartLifecycle` 支撑 `CacheBus` 的 Bloom/L1 广播。
   - [RabbitMqConfig.java](../../../src/main/java/com/linkforge/config/RabbitMqConfig.java)：显式把 Spring 托管的 `ObjectMapper`（含 `JavaTimeModule`）注入 `Jackson2JsonMessageConverter`——如果不这样覆盖，默认转换器无法序列化 `ClickEvent` 里的 `LocalDateTime`，会导致每条点击事件全部被扔进死信队列（`MQ-11`）。
   - [SchedulingConfig.java](../../../src/main/java/com/linkforge/config/SchedulingConfig.java)：覆盖默认单线程 `@Scheduled` 调度器为多线程池，防止 Outbox Relay、Webhook Flusher/Relay、Bloom 重建、恶意名单同步与 `BacklogGauges` 互相卡死。
4. **生命周期钩子精确排序（`Spring-02`）**：
   - **`@PostConstruct`**：`CodeBloomFilter.subscribe()` 与 `UrlLocalCache.subscribe()` 先向 Redis 容器注册订阅，`BacklogGauges.register()` 注册 6 个 Micrometer Gauge；
   - **`ApplicationRunner`**（[BootstrapDataLoader.java](../../../src/main/java/com/linkforge/bootstrap/BootstrapDataLoader.java)）：在非 prod 且开启 bootstrap 时幂等创建默认租户与演示账号；
   - **`@EventListener(ApplicationReadyEvent.class)`**：`CodeBloomFilter.load()` 在应用彻底就绪后全量加载现有短码入布隆过滤器——**为什么订阅在 `@PostConstruct`、全量加载在 `ApplicationReadyEvent`？** 为了保证“先订阅广播、再扫库灌注”，彻底堵死“扫库到订阅之间的空窗期丢失新建短码”的竞态！
   - **`@PreDestroy`**：`ShortLinkCrudService.shutdownEvictor()` 与 `WebhookDeliveryRelay.shutdown()` 在优雅停机时有序排空线程池（`Spring-12`）。
5. **消除循环依赖的架构重构（`Spring-03`）**：
   - 早期 `ShortLinkService` 曾是一个千行上帝类；现已按职责拆分为 `RedirectResolutionService`、`ShortLinkCrudService`、`LinkRoutingVersionService`、`LinkBulkImportService` 四大核心服务，原 [ShortLinkService.java](../../../src/main/java/com/linkforge/link/service/ShortLinkService.java) 退化为 121 行的薄门面，依赖关系严格保持 DAG 无环。
6. **统一响应与异常收口（`Spring-07/08`）**：
   - 所有业务接口统一返回 [ApiResponse.java](../../../src/main/java/com/linkforge/common/result/ApiResponse.java) / [PageResponse.java](../../../src/main/java/com/linkforge/common/result/PageResponse.java)；
   - Controller 层抛出的 `BizException`、`RateLimitedException`（附 `Retry-After` 头）、参数校验异常与兜底异常统一由 [GlobalExceptionHandler.java](../../../src/main/java/com/linkforge/common/exception/GlobalExceptionHandler.java) 翻译为脱敏 JSON，绝不向客户端泄露堆栈或 SQL；
   - Filter 层安全异常不进 `@RestControllerAdvice`，由 `SecurityConfig` 的 `AuthenticationEntryPoint`（401）与 `AccessDeniedHandler`（403）独立收口（详见第 07 章）。

---

## 四、Flyway V1–V23 数据库演进史与核心索引设计（联动 `MySQL-01/02/04/05/06/18`、`Spring-18`）

看懂 [src/main/resources/db/migration/](../../../src/main/resources/db/migration/V1__baseline_schema.sql) 的 23 次迁移，就等于看懂了 LinkForge 从“能跑的 CRUD”进化为“春招生产级架构”的完整历史：

| 迁移阶段 | 版本号 | 核心表 / 变更 | 解决的工程问题（关联基础题） |
| :--- | :---: | :--- | :--- |
| **地基与核心业务** | `V1`–`V4` | `lf_tenant`、`lf_user`、`lf_short_link`、`lf_click_log`、`lf_click_daily`、`lf_outbox`、`lf_consumed_event`、`lf_click_dim_daily`；V4 将 `code` 改 `utf8mb4_0900_bin` | 建立多租户短链 + Transactional Outbox + 幂等消费 + 维度预聚合；解决 MySQL 默认 `utf8mb4_0900_ai_ci` 不区分大小写导致 `aB1` 与 `ab1` 冲突（`MySQL-01/02`） |
| **开放平台与安全** | `V5`–`V9` | `lf_api_key`（V8 扩 `scope`）、`lf_webhook_endpoint`、`lf_webhook_delivery`、`lf_webhook_agg_buffer`、短链 `access_password_hash` | 支撑双 Scope API Key、密码保护短链、单次与聚合双模式 Webhook |
| **动态路由与团队协作** | `V10`–`V16` | `lf_link_variant`（V13 扩 `match_rule`/标签，V16 改变体桶大小写敏感）、`lf_refresh_token` + `token_version`、`lf_tenant_invitation`、`lf_malicious_host`、`lf_webhook_flush_state` | 实现 A/B 动态路由、双 Token 轮换与重用检测、租户邀请与 RBAC、恶意域名库、聚合单调 `flush_seq` |
| **版本化发布与归因** | `V17`–`V19` | `lf_short_link.link_version`、`lf_link_version`（不可变快照表）、`lf_click_log.link_version` & `variant` | 乐观锁发布/非破坏性回滚 + 点击按跳转当下版本归因，不污染历史报表（`MySQL-17`） |
| **性能、幂等与多实例治理** | `V20`–`V23` | **V20** 积压采样索引；**V21** `lf_link_create_idempotency`；**V22** 租户分页与对账回看索引；**V23** `locked_until` 租约列 + 租约索引 + `idx_click_log_link_time_ip` 覆盖索引 | 同事务建链幂等（不依赖 Redis）、`FOR UPDATE SKIP LOCKED` 多实例无冲突认领、消除统计回表与对账 filesort（`MySQL-05/06/15/18`） |

### 4.1 必须记住的 5 条生产级复合索引（面试 `EXPLAIN` 杀手锏）

| 索引名（迁移版本） | 所在表与列序 | 服务的查询与优化收益 |
| :--- | :--- | :--- |
| `uk_code`（V1/V4） | `lf_short_link(code)` (`utf8mb4_0900_bin`) | 跳转权威行读精确唯一索引点查 + 短码防撞兜底 |
| `idx_link_tenant_creator_del_id`（V22） | `lf_short_link(tenant_id, created_by, deleted, id)` | 支撑 `pageOwn()` 租户分页按 `id DESC` 扫描，严格最左匹配（`MySQL-06`） |
| `idx_click_log_link_time_ip`（V23） | `lf_click_log(link_id, clicked_at, ip)` | **覆盖索引（`Using index`）**！`/stats` 窗口 PV、日序列与 `COUNT(DISTINCT ip)` UV 全程免回表（`MySQL-05`） |
| `idx_click_log_event_clicked_id`（V22） | `lf_click_log(event_id, clicked_at, id)` | 支撑 `ClickLogReconciler` 7 天有界窗口查 `event_id IS NULL AND clicked_at >= cutoff ORDER BY clicked_at, id`，零 `filesort`（`MySQL-06/18`） |
| `idx_outbox_status_lock` / `idx_webhook_del_status_lock`（V23） | `(status, locked_until, id)` | 支撑多实例 Relay `FOR UPDATE SKIP LOCKED` 仅锁定少量到期行而非全表扫描（`MySQL-15/16`） |

---

## 五、面试怎么讲与自检清单

### 30 秒架构开场口述版
> LinkForge 是我基于 Java 17、Spring Boot 3.3.5、MySQL 8、Redis 7 和 RabbitMQ 4.4.1 做的多租户短链与点击分析平台。架构上我刻意选择了 **12 包高内聚的模块化单体** 而不是硬拆微服务：核心写操作靠 MySQL 本地 ACID 事务保强一致，高并发 302 跳转靠“限流 + 进程内 Bloom + L1/空值 + 不可变版本快照缓存 + SingleFlight”扛读流量，点击聚合和 Webhook 靠 Transactional Outbox + RabbitMQ + 幂等消费异步解耦。目前 Flyway 演进到 V23，有 602 个单测和 Testcontainers 真实容器集成测试，以及 4 项 CI 故障恢复演练。

### 高频连环追问（3 题）
1. **为什么要把 `ShortLinkService` 拆成 4 个服务，还要保留薄门面？**
   - 答：拆开后 `RedirectController` 直接注入热路径 `RedirectResolutionService`，不背任何 CRUD/导出/CSV 依赖，测试隔离度与依赖图（无循环依赖）清晰得多；保留薄门面 `ShortLinkService` 是为了在不破坏既有调用方和测试契约的前提下完成平滑重构。
2. **为什么 MyBatis-Plus 配了 `@TableLogic`，有些 Mapper 还要手写 `deleted = 0`？**
   - 答：MyBatis-Plus 的逻辑删除拦截只作用于内置 `BaseMapper` 方法和 `Wrapper` 生成的 SQL；一旦写了 `@Select`/`@Update` 自定义原生 SQL（例如 `FOR UPDATE` 行锁查询或复杂聚合），框架不会帮你自动注入 `AND deleted = 0`，漏写就会把已删数据读出来（联动 `Spring-17`）。
3. **为什么短码列要单独在 V4 改成 `utf8mb4_0900_bin`？**
   - 答：MySQL 8 默认排序规则 `utf8mb4_0900_ai_ci` 是大小写不敏感（`ci`）的，Base62 短码里 `Ab12cD` 和 `ab12cd` 会被唯一索引判成同一个码，直接把 62 进制有效空间砍掉大半；改成 `utf8mb4_0900_bin`（且 NO PAD）才能做到严格区分大小写与尾部空格（联动 `MySQL-01`）。

### 源码自检清单
- [ ] 打开 [LinkForgeProperties.java](../../../src/main/java/com/linkforge/config/LinkForgeProperties.java)，能说出 `l1`、`bloom`、`singleFlight`、`mq`、`webhook` 五组核心开关的默认值。
- [ ] 打开 [V23__p2_lease_and_indexes.sql](../../../src/main/resources/db/migration/V23__p2_lease_and_indexes.sql)，能向面试官手画出 3 个新索引各自加速了哪条 SQL。
- [ ] 打开 [RabbitMqConfig.java](../../../src/main/java/com/linkforge/config/RabbitMqConfig.java)，能解释第 58 行把 Spring `ObjectMapper` 传给 `Jackson2JsonMessageConverter` 避免了什么线上故障。
