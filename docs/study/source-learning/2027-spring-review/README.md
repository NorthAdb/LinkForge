# LinkForge 源码导读与 2027 春招打磨报告

2026-12-02 · 基准提交 `03939fab2004f242bc6469ad2c6c2ec6cd29681f` · 按中国大陆 Java 后端实习评估

三轮调研已定稿。决定开发顺序看[综合决策定稿](decision-report.md)，复核已经实测的并发、统计和消息结果看[第三轮实验](round-3.md)。本页保留第一轮的架构图、测试范围与当时判断。

春招 T01–T15 已全部验收。合并提交、对应 CI 和逐项验收记录见[任务书](development-plan.md#交付状态与合并验证)。另有 P2 单条建链幂等的[独立验收](p2-create-idempotency-evidence.md)。本页的评分、五张图和问题清单以调研基线为准。查看交付后的跳转、消息与观测链路可打开[仓库架构图](../../../README.md#-架构总览)。

## 结论

**以调研基线 `03939fa` 评估，项目得分 78/100。** 项目已经能支撑一段有技术深度的面试。它实现了多租户短链管理、跳转及点击统计，也具备事务型 Outbox、消费者幂等、回补、测试和观测。最值得打磨的是 **短链跳转的状态与目标一致性、当前提交的性能基线、事件链故障恢复**。这些主题可以用同一套代码、实验和数据串成故事。

| 评分项 | 得分 | 判断 |
| --- | --- | --- |
| 业务完整性与可演示性 | 18/20 | 从创建、访问到统计完整，租户和权限有业务边界 |
| Java 后端技术深度 | 21/25 | 事务、缓存和 MQ 有真实权衡，可以追问到代码与数据 |
| 正确性与可维护性 | 16/20 | 有边界测试，跳转路径混合新旧数据，短链服务承担过多职责 |
| 工程交付 | 13/15 | 有 Flyway、Compose、CI 和指标，完整应用镜像与版本维护有补课空间 |
| 性能证据与面试表达 | 10/20 | 有历史实验，当前提交缺少可复述的对照结果，核心故事容易被功能数量淹没 |

分数针对仓库和已有证据。实际面试表现取决于能否独立讲出取舍、故障模式和实测结果。88 分是调研时的目标。实际交付与复核入口见[开发任务书](development-plan.md#交付状态与合并验证)。

## 一、从五张图读源码

| 顺序 | 图 | 看完要能回答 |
| --- | --- | --- |
| 1 | [运行架构](01-runtime/01-runtime.html) | 一个 Java 进程承担哪些职责，三个基础设施各自持有什么？ |
| 2 | [源码目录](02-source-tree/02-source-tree.html) | 从 HTTP 入口、测试和迁移分别去哪里读？ |
| 3 | [跳转热路径](03-redirect/03-redirect.html) | 什么能提前 404，缓存命中后还有几类 SQL，HEAD 和 GET 的副作用是什么？ |
| 4 | [点击统计与 Webhook](04-events/04-events.html) | 哪些工作发生在 302 前，哪一步确认投递，重复事件怎样去重？ |
| 5 | [部署与观测](05-deployment/05-deployment.html) | JVM 和中间件分别跑在哪里，Prometheus 如何抓取，Grafana 从哪里取数据？ |

这些是独立 HTML，浏览器打开后可缩放和查看源码引用。五张图使用同一提交的源码证据，共通过 75 处引用校验。另有 本机生成的 Archify Java 静态分析工作台（仓库根目录下的 `.archify/linkforge-review-20261202/code-analysis/analysis/repo.analysis.html`），供本机查看依赖关系和复杂度热点。

### 应用怎么分工

- **入口与部署**。Spring Boot 主类启动应用。浏览器控制台是随应用提供的静态 HTML，管理 API 是 Spring MVC 控制器。默认 Compose 启动 MySQL、Redis、RabbitMQ，应用在宿主 JVM 跑。启用观测 profile 时增加 Prometheus 与 Grafana。 [启动入口](../../../src/main/java/com/linkforge/LinkForgeApplication.java) · [应用配置](../../../src/main/resources/application.yml) · [Compose](../../../docker-compose.yml)
- **身份与租户**。`user` 负责用户和团队，`auth` 处理会话，`security` 承接 JWT、API Key、二维码共享与指标鉴权，`apikey` 负责租户 API Key。公开跳转和管理接口经过不同的授权规则。读详情和统计时还要看业务层如何按租户定位对象。 [SecurityConfig](../../../src/main/java/com/linkforge/security/SecurityConfig.java) · [团队服务](../../../src/main/java/com/linkforge/user/service/TeamService.java)
- **短链命令与跳转**。管理入口创建、查找、编辑、启停、导入导出。创建在数据库约束下处理短码冲突，事务保存短链与变体，随后处理 Bloom、缓存和幂等结果。公开访问通过限流、Bloom、负缓存、主记录检查、访问门禁和变体选择，才生成跳转结果。 [ShortLinkController](../../../src/main/java/com/linkforge/link/controller/ShortLinkController.java) · [ShortLinkService](../../../src/main/java/com/linkforge/link/service/ShortLinkService.java) · [RedirectController](../../../src/main/java/com/linkforge/link/controller/RedirectController.java)
- **统计与订阅**。符合条件的 GET 在 302 前执行点击事务，默认写明细与 Outbox。Relay 异步发布到 RabbitMQ。消费者用 `eventId` 去重，并在同一事务写日汇总、维度汇总及启用时的 Webhook 投递或窗口缓冲。Webhook Relay 另行发送 HTTP。同步明细已落库但统计未消费时，有定时回补。 [点击事务](../../../src/main/java/com/linkforge/stats/service/ClickRecordService.java) · [消费事务](../../../src/main/java/com/linkforge/stats/service/ClickStatsService.java) · [回补实现](../../../src/main/java/com/linkforge/stats/service/ClickLogReconciler.java)
- **工程工具**。Flyway V1–V15 记录数据库演进。Maven 的 Surefire 跑单测，Failsafe 跑 Testcontainers 集成测试。脚本覆盖烟测、MQ、Outbox、故障演练与压测。生产 profile 关闭 Swagger 与控制台路由。 [SQL 迁移](../../../src/main/resources/db/migration) · [CI](../../../.github/workflows/ci.yml) · [演练脚本](../../../scripts)

### 数据模型读法

| 业务对象 | 关键表与标识 | 阅读时的重点 |
| --- | --- | --- |
| 租户与身份 | `lf_tenant`、`lf_user`、`lf_tenant_invitation`、`lf_refresh_token`、`lf_api_key` | 用户名按租户唯一，邀请和凭证各有自己的存储、撤销与生命周期 |
| 投放和路由 | `lf_short_link`、`lf_link_variant`、`lf_malicious_host` | `code` 全局唯一并区分大小写，变体按 `link_id + variant_key` 唯一，规则与目标一起决定路由 |
| 点击事实与报表 | `lf_click_log`、`lf_click_daily`、`lf_click_dim_daily` | 明细支持时间窗口、UV 和导出，预聚合服务于日维度统计，异步消费会产生可见延迟 |
| 异步可靠性 | `lf_outbox`、`lf_consumed_event` | Outbox 记录投递进度，消费表的唯一事件 ID 保护统计事务 |
| Webhook | `lf_webhook_endpoint`、`lf_webhook_delivery`、`lf_webhook_agg_buffer`、`lf_webhook_flush_state` | 端点配置、发送状态与聚合窗口各有独立语义 |

这些表间关系主要通过 ID、索引和应用事务维护。讲数据一致性时，从迁移文件确认物理约束，再到服务层看哪个写事务维护关系。 [迁移目录](../../../src/main/resources/db/migration)

**两条适合补读的支线。** 认证侧可以顺着 JWT 过滤器看到用户状态和令牌版本的数据库校验，再读刷新令牌轮换与撤销锁序。路由侧可以复盘按设备、系统、语言和时段缩小候选集后的加权抽样。当前随机分流以请求为单位，A/B 报表衡量点击分布是否符合权重，并对窗口内变更或条件路由返回不可评估。简历上可称为“条件路由和流量分布诊断”。 [JWT 过滤器](../../../src/main/java/com/linkforge/security/JwtAuthFilter.java) · [会话服务](../../../src/main/java/com/linkforge/auth/SessionService.java) · [统计服务](../../../src/main/java/com/linkforge/stats/service/ClickStatsService.java)

## 二、代码审查

### P0 · 缓存命中仍读库，最终目标可能来自旧版本

通过 IP 限流、Bloom 和负缓存后，`resolveTarget` 查 L1，再按需查 Redis L2。这两层保存 URL 字符串。随后无条件调用 `singleFlight.run(code, () -> rowLoader.load(code))`。通过状态、过期、URL 和访问门禁后，`pickVariant` 还会查变体表，即使没有任何变体。对典型串行、成功的 GET 或 HEAD，跳转解析有 **2 次 MySQL SELECT**。同进程重叠的请求可能共享主记录查询，变体查询仍独立。Bloom 或负缓存提前拒绝的请求可以不查这两张表。合格 GET 默认还提交点击事务，HEAD 没有这笔写。 [缓存与主表](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1080-L1129) · [门禁与变体](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1142-L1194)

**一致性影响已定位到源码分支。** 目标策略用主记录的最新 URL，普通短链最终优先采用缓存 URL。跨实例缓存失效延迟或 Redis 写入失败时，门禁读取的目标和实际 `Location` 可能属于不同版本。当前写入后有广播和延迟删除，这些机制可以缩短部分不一致窗口。窗口长度受失败模式影响，源码里的约 1 秒是正常延迟删除策略的设定，不能作为所有故障下的保证。 [更新后动作](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L965-L979) · [Redis 失败分支](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1444-L1476)

L1 命中省去的是那一次 URL 的 Redis GET。请求前面仍有 Redis 滑动窗口与负缓存检查。测量时分别看 URL 缓存命中率、按请求产生的 Redis 操作和数据库查询数。历史脚本的 Redis 全局 keyspace 指标会纳入其他键与连接活动。 [跳转前置步骤](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1061-L1109) · [压测脚本](../../../scripts/bench.sh)

**我会分两步做。** 第一阶段让实际跳转与门禁使用同一份权威数据，补旧缓存、普通短链、变体和门禁切换的回归，并测主表与变体两条 SELECT 的次数和耗时。若最终目标来自变体，也验证策略判定覆盖最终路由。第二阶段先审定启停、删除、密码变更的生效窗口，再设计带版本的跳转快照，统一保存状态、到期时间、目标、规则和门禁校验需要的版本。高风险变更要有强制回源或可靠的版本校验策略。缓存过期、跨实例丢通知、读旧值回填、Redis 故障、并发编辑都进入测试矩阵。安全语义允许时，热缓存可以做到 **解析零 SELECT**，GET 的点击写仍需单独统计。若禁用和改密必须立即生效，选择保留权威读取，并通过主记录与变体的单次一致加载来缩减查询次数。

### P0 · 跳转延迟包含点击持久化，当前性能缺可比基线

默认 GET 等点击事务完成才响应。即便关同步明细、保留异步统计，当前 Outbox 仍先在请求事务写入。数据库写失败后跳转继续，点击可能缺失。历史压测属于 `df904f8` 的 Windows 环境，早于当前 Outbox 等实现，报告中早期“回源零次”的表述也不能套用到当前分支。 [点击策略](../../../src/main/java/com/linkforge/stats/service/ClickRecordService.java) · [跳转失败放行](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1023-L1043) · [历史压测](../../bench.md)

在固定资源的 Linux 上跑四组对照：HEAD 热码、GET 默认、GET 仅 Outbox、GET 关闭点击写的诊断场景。再测 Redis 故障、冷热码混合及两实例。记录提交、硬件、JVM、并发、请求分布、正确状态码和超时比例，测每请求 SQL、MySQL 连接池等待、P50/P95/P99、QPS、Outbox 最大积压年龄及丢失或重复量。等数据区分读瓶颈和写瓶颈，再决定保留持久化优先，或为明确接受统计损失的场景提供单独模式。

### P1 · 双实例 Relay 缺少发送前领取

Outbox 和 Webhook 都先查 PENDING 再对外发送，随后用状态条件更新记录。状态条件能防止终态被后续重试覆盖，两个实例同时读到同一任务时仍可能各发送一次。内部点击统计有事件去重，外部 Webhook 需要接收者按稳定事件 ID 幂等。建议用短事务领取任务并写入有过期时间的租约，事务外发消息，再用领取标识条件回写。补两实例并发、宕机回收、发送成功但状态未更新、失败或死信重放。对外明确宣告至少一次的语义。 [Outbox SQL](../../../src/main/java/com/linkforge/stats/mapper/OutboxMapper.java) · [Webhook SQL](../../../src/main/java/com/linkforge/webhook/mapper/WebhookDeliveryMapper.java) · [发布确认](../../../src/main/java/com/linkforge/stats/mq/RabbitClickEventPublisher.java)

### P1 · 补数查询、数据保留和 Bloom 重建需要规模验证

回补查询对同步点击明细和已消费事件做反连接。UV 用明细做 distinct。当前 SENT 清理器只修剪已成功投递的 Outbox 和 Webhook 行。再加上 Bloom 重建一次读取全部短码，持续数据增长会影响扫描、内存和写入压力。用代表性数据执行 `EXPLAIN ANALYZE`，保留原计划、扫描行数和耗时。按实际查询考虑游标或增量回补、点击明细和去重表保留期。删去重记录前，要先确定最大可重放周期。Bloom 若实测出现明显峰值，再做游标分页和原子切换，并检查漏通知后的恢复窗口。 [点击 SQL](../../../src/main/java/com/linkforge/stats/mapper/ClickLogMapper.java) · [已发送清理](../../../src/main/java/com/linkforge/retention/SentRowCleanup.java) · [Bloom 重建](../../../src/main/java/com/linkforge/link/support/CodeBloomFilter.java)

跨实例还存在新码可见性风险。创建完成后用 Redis Pub/Sub 通知其他实例更新其进程内 Bloom。另一实例若漏收插入事件，旧 Bloom 过滤器的负判可能在数据库查询前拒绝新码。验收时单列“实例 A 创建、实例 B 跳转、通知丢失后的恢复”，并把最大恢复时间作为部署配置的取舍。 [创建后动作](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L451-L460) · [缓存通知](../../../src/main/java/com/linkforge/link/support/CacheBus.java)

### P1 · 模块边界和部署可复现性

Archify 在工作区扫描了 151 个 Java 文件，分析范围排除了测试和生成代码。规则报告 25 条线索，其中一个目录级循环涉及 7 个模块。代表性路径是 `apikey ↔ security`。`resolveTarget` 的圈复杂度为 31，`update` 为 28。这些是静态结构信号。实际改造优先围绕跳转一致性提取“加载跳转数据”和“执行门禁”两个职责，再考虑分出导入和编辑流程。鉴权过滤器依赖的能力边界适合跟认证变更一起收敛。交付侧可以补应用镜像、固定依赖标签、Linux Compose 烟测、恢复演练和 CI 产物链接。 [CI](../../../.github/workflows/ci.yml)

## 三、岗位样本与技术栈时效

样本取自 2026-12-02 可查的公开说明，用于判断准备方向。2027 春招具体批次、毕业区间、地点与到岗时长以每个岗位当期公告为准。

| 样本 | JD 关注点 | 对 LinkForge 的启示 |
| --- | --- | --- |
| 深智易 · 服务端开发实习 | Java、算法、网络、数据库，Spring Boot、MyBatis/Plus、MySQL，了解 Redis/MQ/微服务 | 当前项目覆盖业务栈。复习 SQL、网络与并发原理，能解释索引、事务边界和 HTTP 方法。 [实习僧 JD](https://www.shixiseng.com/intern/inn_voijnts70nd5?pcm=pc_SearchList) |
| 元能星泰 · 后端工程师实习 | Java/Spring、MySQL/Redis、REST、Linux/Docker，有业务专属 AI 要求 | 用完整 API 和 Linux 部署证明应用能力。AI 是该岗位的额外匹配点。 [实习僧 JD](https://www.shixiseng.com/intern/inn_tmxcjj0ubct0?pcm=pc_SearchList) |
| 滴滴 · 后端研发实习 MJ020859 | Go 优先，接受 Java 等，关注数据库、REST、安全、监控与排障，同时要求 MCP/SSE | Outbox、观测和故障定位适配通用部分。语言偏好和 AI 差旅场景要单独评估。 [实习僧 JD](https://www.shixiseng.com/intern/inn_vpirzazbusad?pcm=pc_SearchList) |
| 墨泊可士 · 后端开发实习 | 至少一门后端语言，接口开发、性能优化、排障，基础数据库和中间件 | 当前版本的可解释压测会直接补强项目。 [实习僧 JD](https://www.shixiseng.com/intern/inn_seuhuupawdii?pcm=pc_SearchList) |

| 小红书 · 后端开发日常实习 | Java 数据结构、JVM、并发包、MySQL 设计、Spring/Dubbo，另有 AI 工程要求 | 从当前 SingleFlight、事务和 SQL 讲起，补 JVM、并发原理与目标团队要求。 [牛客 JD](https://www.nowcoder.com/jobs/detail/424185) |
| 字节跳动 · 后端开发实习，2026 年已结束样本 | Java 并发、Spring、MySQL 执行计划、Redis 热点、MQ 可靠性与幂等 | 作为同类岗位能力参考，现有 RabbitMQ 题材可直接用于讲可靠性。 [牛客历史 JD](https://www.nowcoder.com/jobs/detail/447235) |

美团招聘 FAQ 也将应届与实习按招聘计划和毕业时间分别定义。投递前先确认自己属于暑期、日常还是应届批次，再核对每周和连续到岗要求。 [美团校园招聘 FAQ](https://zhaopin.meituan.com/web/question/campus)

| 当前技术 | 时效判断与建议 |
| --- | --- |
| Java 17 | 仍是 LTS，可保留语言基础。建议验证 Java 21 的 CI 与运行环境，再决定是否提升编译基线。 [Oracle Java 路线](https://www.oracle.com/java/technologies/java-se-support-roadmap.html) |
| Spring Boot 3.3.5 | Spring Boot 技能仍匹配 JD，3.3 已越过开源支持窗口。建议以 3.5 最后 OSS 补丁作为迁移中间站，目标选当时受支持的 Boot 4 分支，优先验证 Spring Security、Jackson、AMQP、MyBatis-Plus Boot 4 starter 与 springdoc 兼容。 [Spring 支持模型](https://jcp.org/aboutJava/communityprocess/ec-public/materials/2025-02-11/Spring_release_model.pdf#page=4) · [3.5 OSS 公告](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) · [Boot 迁移指南](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide) · [MyBatis-Plus 官方快速开始](https://baomidou.com/getting-started/) · [springdoc 兼容表](https://springdoc.org/#what-is-the-compatibility-matrix-of-springdoc-openapi-with-spring-boot) |
| MySQL 8.0 | 官方已宣布该分支于 2026 年 4 月结束生命周期。建议迁到 8.4 LTS，尤其要验证 Compose 仍使用的 `--default-authentication-plugin` 参数、历史库迁移、索引与时区。 [MySQL 公告](https://blogs.oracle.com/mysql/mysql-9-7-is-out-and-the-community-wins) · [8.4 兼容性说明](https://blogs.oracle.com/mysql/wp-content/uploads/sites/102/2026/02/introducingmysqlheatwavemigrationassistant-260129114739-38583793.pdf#page=44) |
| Redis 7 | 能覆盖 JD 常见的缓存、Lua 和限流。将浮动的 `7-alpine` 固定为验证过的受支持版本和补丁。官方仍列出 7.2/7.4 扩展支持。 [Redis 版本管理](https://redis.io/docs/latest/operate/oss_and_stack/install/version-mgmt/) |
| RabbitMQ 3.13 | 产品和 AMQP 知识仍有岗位价值，3.13 社区支持已结束。升级到受支持的 4.x，并针对 Confirm、Return、DLQ、重放和已有数据验证。 [RabbitMQ 发布与支持](https://www.rabbitmq.com/release-information) |
| Prometheus、Grafana、Docker、CI | 对工程实习有价值。优先产出一次可复现监控与排障记录，同时在升级分支核对镜像维护状态。 [现有观测配置](../../../ops/observability) |

如果目标 JD 明确要求 Kafka、Spring Cloud 或 Kubernetes，按岗位做一个有验收的小练习，分别能讲清分区顺序与消费、服务治理或编排。常规 Java 后端方向，先把当前缓存和事件一致性讲透，再按目标岗位分配时间。

## 四、面试官追问与求职者准备

| 面试官会追问 | 你应该拿出的证据 |
| --- | --- |
| Redis 命中为什么还查库？两次 SQL 分别查什么？ | 画出主表与变体，复述状态门禁顺序，用 SQL 计数区分串行、并发、404 和 HEAD |
| 刚禁用或改密，另一个实例还能不能跳？ | 说明主表权威、缓存旧值窗口和 SingleFlight，并展示双实例、失效丢失与回源测试 |
| Broker ACK 后宕机，点击和 Webhook 会发生什么？ | 从 Outbox 重投、消费去重、接收端幂等讲起，用一次恢复演练证明统计数量 |
| UV 和点击数口径为什么可能暂时不同？ | 区分明细和异步汇总，展示观测的延迟与回补，说明时间窗口与唯一访客定义 |
| 项目里最难的是哪件事？你具体改了什么？ | 一张改造前后对照图、一份测试或压测记录、一个自己的提交，以及可陈述的剩余边界 |

建议准备 90 秒主讲稿：

> LinkForge 是一个多租户短链和点击分析平台。租户创建短链，访问者通过公开跳转入口，点击事件经 Outbox 和 RabbitMQ 汇总到报表。我重点梳理了两个问题：跳转时状态、访问门禁和目标如何保持一致，以及消息重投怎样避免重复统计。当前实现的 URL 缓存命中后仍读取主表，通过门禁后还查询变体，所以我会先用查询计数和延迟基线定位开销，再用真实的改造前后实验说明取舍。

具体改动和数字只有完成后才写进简历。可用的现状简历描述是“实现多租户短链管理与点击分析，使用事务型 Outbox 和 RabbitMQ 解耦统计聚合，通过事件唯一键实现消费幂等，覆盖消息补偿与租户隔离集成测试”。按实际贡献选择“实现”“维护”“排查”或“验证”。

## 五、四周打磨顺序

| 时间 | 工作 | 验收 |
| --- | --- | --- |
| 第 1 周 | 跑 Linux 基线，确认查询计数，修复实际跳转与门禁取数不一致 | 普通链、变体链、HEAD、旧缓存回归，基线保留环境、日志与 SQL 指标 |
| 第 2 周 | 明确即刻生效和可接受陈旧窗口，精简跳转读取路径或实现版本化快照 | 缓存命中查询数符合设计，启停、删除、改密、多实例和缓存故障可回归 |
| 第 3 周 | 做 RabbitMQ 停启、重复投递、Relay 双实例演练，按证据补领取与告警 | 能说明事件分别停在哪一步、如何恢复、是否重复、报表最终是否收敛 |
| 第 4 周 | 分批迁移依赖与镜像，缩短演示路径，做两轮模拟面试 | Linux 可复现启动，有 HTTPS 或本机演示流程、两组实测对照和一份技术决策说明 |

## 本轮验证范围

图以固定提交为证据。五张图均通过 Archify 自动验证，并检查了各自的桌面截图。Java 静态分析扫描了本次工作区。开始时已有 `GlobalExceptionHandler.java` 与旧导读模块文档的未提交修改，本次新增的是导读、审查和图表产物。

- `mvn -B test` 通过 226 个单元用例。`node scripts/ui-contract-test.mjs` 通过静态控制台契约检查。
- 原工作区的重点集成测试在 Docker Desktop 上遇到 MySQL 初始化超时。隔离副本仅将测试 MySQL 数据目录挂载到临时内存盘，随后 Failsafe 默认阶段 10 个测试类共 35 个用例通过。Maven 的单独时区阶段因命令行筛选而重复选中相同用例，已结束重复运行。 本机日志位于 `target/spring-review-isolated-verify.log`。
- 两次 SELECT、门禁与旧目标混用、发送前缺少领取均来自代码路径审查。35 个用例验证现有行为，当前提交的 Linux 压测和改造后的对照结果仍待建立。
