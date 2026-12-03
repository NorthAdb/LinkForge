# LinkForge 第二轮审查 · 让投放变更可控，让点击结果可解释

> 下文记录 `03939fa` 的审查发现。修复提交和验收证据见[开发任务书](development-plan.md#交付状态与合并验证)。

2026-12-02｜审查基准 `03939fa`｜面向 2027 年春季 Java 后端实习。[第一轮架构与源码导读](README.md)

**建议把项目定位为供团队运营的短链投放与点击分析服务。** 团队成员编辑投放规则，访问者获得对应的目标，租户使用报表和回调判断投放效果。这个定位带来三条可以验收的承诺：一次修改能知道何时生效，一次路由能解释为什么选择该目标，一次已持久化的点击能查清是否计数和投递。下面的优先级按失信的后果排序。

后续实验证据见[第三轮复核](round-3.md)。本轮推导的停用覆盖、A/a 错桶和发布器忽略退回三个场景均已在隔离环境观察到。三轮实施顺序以[综合决策定稿](decision-report.md)为准。

## 先处理的四项

### 1．按 README 启用 prod，会漏掉关键配置

**已核对实际配置加载。** 使用项目依赖的 Spring Boot 加载同一份 `application.yml`，dev 下得到 correlated confirm、publisher returns、mandatory，以及拒绝异常消息重新入队的设置。换为单独的 prod，四个配置项均未设置，`linkforge.jwt.secret` 绑定也消失。原因是这些共享设置和 `JWT_SECRET` 的别名写在 dev 文档段中。JwtService 构造时直接取密钥字节。只提供 README 中的变量、没有外部补齐配置时，存在启动失败；若只单独补密钥使其启动，消息投递语义仍可能不同。已有 ProdProfileIT 使用 test + prod，测试配置恰好提供相关值。[配置分段](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/application.yml#L55) · [JWT 构造](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/security/JwtService.java#L21) · [生产配置测试](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/test/java/com/linkforge/ProdProfileIT.java#L22)

**验收。** 将 JWT 绑定、发布确认和消费者异常处理放入公共配置，开发默认地址保留在开发环境。CI 使用发行包、仅 prod 和文档列出的环境变量启动，验证建链、真实消费、消息去向和公开端点。测试还应覆盖缺必填配置时的可定位启动错误。本轮执行了配置加载探针，完整 prod 部署属于后续验收。

### 2．修改标题和停用链接可能互相覆盖

**源码确认写法，后果由并发交错推导。** PATCH 在事务前加载整条 ShortLink，修改部分字段后执行 `updateById(link)`。启停也采用加载实体、修改状态、回写实体的做法。实体没有版本条件。两个请求读到同一旧值时，稍后提交的标题编辑可能把已停用的状态写回启用，或者启停把新标题覆盖。主表与变体在单个请求内一起回滚，已有的原子性测试覆盖了这个优点；两个合法请求都成功提交是另一种情形。[PATCH 读取](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L913) · [事务回写](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L965) · [启停](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L991) · [实体字段](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/entity/ShortLink.java#L11)

**验收。** 普通 PATCH 只写请求显式修改的列。涉及规则集整体替换时使用版本号比较并递增，冲突返回 409；写后缓存与同一个提交版本关联。两个线程都读到旧版后依次提交，最终结果要么保留两项兼容变更，要么对过期请求明确返回冲突。另测迟到的缓存回填。先完成这一项，再尝试让热点跳转免查主表。

### 3．A/B 的两个合法分组可在报表中合并

**已读取本机项目库列定义，只查询元数据。** `lf_link_variant.variant_key` 是 `utf8mb4_0900_bin`，明确支持 `A` 与 `a` 成为两个分组。`lf_click_dim_daily.dim_value` 实际是 `utf8mb4_0900_ai_ci`。统计唯一键使用该列，写入通过冲突累加，查询也按该列分组。于是同一链接同一天的两个分组可能共用一个统计桶。Java 最后按大小写区分的键取计数，显示的分流偏差可能源于存储口径。[变体定义](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/db/migration/V10__link_variant.sql#L11) · [统计唯一键](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/db/migration/V3__click_dim_daily.sql#L11) · [统计读写](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/mapper/ClickDimDailyMapper.java#L23) · [报表对齐](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickStatsService.java#L231)

**验收。** 为变体统计选用区分大小写的稳定标识，评估修改公共维度列对其他维度的影响。向两个分组分别计入 2 和 3 个独立事件，断言维度详情和 A/B 报表分别返回 2、3，总量为 5。迁移前盘点受影响的数据，依据仍保留的原始明细重建对应窗口。只有合并后的总数时，无法反推两个桶原先各有多少点击。

### 4．消息被 RabbitMQ 退回时，Outbox 有误标 SENT 的窗口

**已核对项目与 Spring AMQP 3.1.7 源码，未在现有 Broker 更改路由。** 项目发送时把事件 ID 放进 `CorrelationData`，回调却读取 AMQP 消息属性 `correlationId`，再到进程内集合里按事件 ID 查。当前发布代码没有显式设置该消息属性。框架关联 mandatory return 使用专用关联信息，并把退回消息写到原 `CorrelationData`。Exchange 确认收到与消息成功路由到队列是两个条件，前者可以在消息被退回时成立。误标成功后，默认双写模式尚可凭同步明细回补；仅 Outbox 模式在此前没有同步明细，影响更大。[发布与回调](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/mq/RabbitClickEventPublisher.java#L34) · [标记 SENT](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java#L56) · [回补开关](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickLogReconciler.java#L32) · [对应版本的框架实现](https://github.com/spring-projects/spring-amqp/blob/v3.1.7/spring-rabbit/src/main/java/org/springframework/amqp/rabbit/connection/PublisherCallbackChannelImpl.java#L1089)

**验收。** 同一个发布尝试在 confirm 为 ACK 且 `CorrelationData.getReturned()` 为空时才推进 SENT。用独立测试 Broker 覆盖正常路由、强制退回和确认超时三种情况。重试保留业务 eventId，消费端验证最终只计一次。这项和双 Relay 重复发送是两个不同的故障窗口。

## 其他值得排期的发现

| 主题与证据等级 | 条件、后果 | 可执行的改造与验收 |
| --- | --- | --- |
| **目标策略与最终 Location** · 源码 | 普通链会混用数据库 URL 与缓存 URL。分流链还有另一条路径：创建时校验每个变体，访问时只对主 URL 评估当前名单，随后选定变体。策略在创建后变更时，两次评估的对象可能不同。[目标判定](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1144) · [最终目标](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1168) · [变体创建校验](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1306) | 把主链准入与最终目标判定作为两个明确步骤，保证发出的 Location 是刚判定的目标。WARN 确认也应绑定该次目标或规则版本，覆盖名单更新和变体切换。 |
| **单条建链幂等** · 源码 | pending 固定 5 秒，提交后直接 SET 结果。慢事务超过租期，或提交后进程在写结果前退出，同键重试可生成另一条随机码。Redis 故障时当前设计有意放行。批量导入已有持有者 CAS，能解决一部分覆盖问题。[取租约](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L168) · [提交后写结果](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L460) · [批量结果 CAS](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L801) | 若对外承诺重试返回同一结果，在 MySQL 以调用者、操作和幂等键建唯一约束，与业务结果同事务，校验请求指纹。两种故障下都验收同键同结果、异请求冲突。 |
| **Webhook 配置与聚合缓冲** · 并发推导 | 模式切换先枚举并清空现有窗口，再更新端点。并发消费可在此间仍按旧模式写缓冲。扫尾只处理启用且仍为 AGGREGATE 的端点，残留窗口可能失去自动处理机会。单次 flush 内已有行锁和事务。[模式切换](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/webhook/service/WebhookService.java#L107) · [写缓冲](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/webhook/service/WebhookService.java#L314) · [扫描条件](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/webhook/mapper/WebhookAggregateBufferMapper.java#L75) | 给端点配置加版本或在入缓冲与切换时统一锁序。用两个事务同时切模式与消费，验证缓冲清空、应发数量守恒。另测删除期间的在途消费。 |
| **租户级 API Key 的所有权** · 业务取舍 | ADMIN 才能签发 TENANT 范围的 Key。认证会重新检查持有人状态与强制改密标记，然后从 Key 行拿 scope。角色降级与禁用走不同分支。因此只降级角色时，已有 Key 的授权寿命需要产品明确。[签发](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/apikey/service/ApiKeyService.java#L76) · [认证](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/security/ApiKeyAuthFilter.java#L128) · [成员变更](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/user/service/TeamService.java#L250) | 选定语义：个人委托随角色收回，或显式租户凭证由管理员交接和撤销。把签发、降级、禁用、移除、再启用写成契约矩阵。已有最后管理员与会话撤销保护应一起回归。 |
| **控制台翻页会显示旧数据** · 已运行最小样例 | 对实际 `loadLinks` 代码让第二页先响应、第一页后响应，得到页码 2、行内容来自第一页。300ms 防抖管不到在途响应；详情页已有判断请求是否仍属于当前视图的逻辑。[列表渲染](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/static/index.html#L896) · [详情页保护](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/static/index.html#L996) | 复用请求序号或 AbortController，渲染前核对筛选和页码快照。同样的逆序响应测试必须保留第二页。 |
| **失败数面板与新鲜度** · 已运行注册表探针 | 使用项目的 BacklogGauges 注册后，实际导出 `linkforge_webhook_failed 0.0`。Grafana 查询的是 `linkforge_webhook_failed_total`，该名称又在测试豁免集合内。采样失败只记日志保留旧值，也会让读者误以为积压稳定。[Gauge](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/observability/BacklogGauges.java#L35) · [面板](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/ops/observability/grafana/dashboards/linkforge-slo.json#L186) · [测试豁免](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/test/java/com/linkforge/observability/DashboardMetricsIT.java#L50) | 修正查询名称，在真实 scrape 上断言名称、类型与值。增加最近成功采样时间、最老待投递年龄。告警演示应覆盖“积压恶化”和“采样停了”。 |
| **大租户查询与 CSV** · 翻页语义由源码确认，成本待量测 | 短链导出按 ID 倒序用页码遍历，并发插入或删除会移动页边界，产生漏行或重复。最多导出 1 万条，接口只返回 CSV。普通成员按 created_by 过滤，而基线短链表索引主要是 code 与 tenant_id。子串搜索及 FIND_IN_SET 标签筛选也值得测。[列表与导出](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L487) · [截断边界](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L538) · [索引](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/resources/db/migration/V1__baseline_schema.sql#L40) | ID 游标加开始时上界，明示截断。若承诺内容也是某一时刻快照，还要处理并发编辑。用倾斜的租户数据跑执行计划，再决定复合索引或标签关联表。 |
| **统计时间与数据保留** · 条件风险 | 点击事件记录 LocalDateTime，Webhook 窗口按消费 JVM 的默认时区解释。异时区实例可能把同一点击放进不同窗口。明细和 Outbox 中还有 IP、完整来源地址与 UA 的副本。当前报告中的 UV 按 IP 去重。[采集字段](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickRecordService.java#L41) · [窗口](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/webhook/support/AggregateWindows.java#L23) · [UV 计算](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/mapper/ClickLogMapper.java#L20) | 事件使用绝对时间，按明确业务时区切报表日。分别定义原始明细、重放事件、汇总的保留期。双时区回放应落入相同窗口，去重保留期应覆盖承诺的重放范围。 |
| **故障时的资源预算** · 代码路径确认，容量待测 | SingleFlight 跟随者超时后各自查询数据库。DB 变慢时会放大并发。外部名单功能启用时整包读入字符串再解析，空有效集合也可能刷新上次成功时间。[跟随者超时](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/support/SingleFlight.java#L81) · [读取名单](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/MaliciousHostSyncService.java#L108) · [成功时间](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/MaliciousHostSyncService.java#L153) | 分别给回源并发、外部响应字节和条目数设置预算；按业务语义处理空批次。测慢依赖时数据库并发峰值、普通租户尾延迟和名单有效条目数。 |
| **恢复进度与租户公平性** · 规模假设 | 补数任务每轮取 ID 最小的 500 条，异常留待下轮；日志按本轮取出条数汇报“reconciled”。大批持续失败的早期记录可能挤占后续健康记录。Relay 同样有按全局 ID 取批和顺序处理。[补数循环](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickLogReconciler.java#L37) · [回补 SQL](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/mapper/ClickLogMapper.java#L14) · [Relay 批次](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java#L45) | 分开记录扫描、成功、重复、失败；加逐项退避与隔离队列。分别测高流量租户和普通租户从点击持久化到统计可见的 P95，再决定是否分片或分配批次。 |

## 怎样让这些工作成为一个有辨识度的项目

### 一条主线：发布可回滚的投放规则

为每次管理修改产生配置版本，保存操作者、变更摘要和生效时间。跳转消费一份明确的路由决策数据，返回之前确定最终目标；点击中携带规则版本和变体标识。这样，运营同学可以回答“昨晚改过规则，今天报表为何和预期不同”。回滚发布一个新版本，历史点击仍保留原归属。最小实现先覆盖编辑、停用和变体替换；保留现有单应用，避免同时引入进程间事务。

**这个选择对缓存设计有直接约束。** 如果承诺停用或改密在下一次访问生效，单靠本地缓存 TTL 和易丢失的广播不能兑现承诺。第一版可以保留一次权威版本读取，合并变体读取、消除新旧 URL 混用。只有明确可接受的陈旧窗口、失效失败后的恢复上限和实测收益后，再开放纯快照快路径。

### 一条证据链：点击从哪里来，丢在哪里，怎样恢复

分别定义四个计数：符合统计口径的跳转、成功持久化的点击、成功聚合的唯一事件、外部确认的投递。HEAD、预取、门禁、写入失败和未订阅回调各有明确归属。默认 GET 写失败仍可返回 302，所以可保证的异步恢复起点是**已持久化事件**。报表接口可展示统计截至时间与计算口径。内部去重承诺和外部至少一次投递分别验收。这样可以同时解释正确性、可用性和资源成本。

| 场景 | 发布前要能展示的证据 |
| --- | --- |
| 两位成员并发修改，同一链接停用又回滚 | 配置版本、冲突或合并结果、第二实例看到的版本、生效延迟 |
| 一条消息被退回、重复投递或积压 | 记录从 PENDING 到终态的条件、唯一聚合次数、最老积压年龄、恢复后的对账差异 |
| 大租户流量增长 | 相同机器、提交、数据分布下的有效 302 比例、每请求 SQL、P95/P99 和连接池等待；逐租户比较统计延迟 |
| 在空 Linux 环境按文档启动 | 独立 prod 启动、V1→当前迁移、一条真实消息被消费、一条可查询的监控信号 |

## 按春招时间分配精力

1. **只有一周**：补 prod-only 冒烟，修变体统计键和指标名，补 mandatory return 契约测试。交付一个能被别人重跑的正确性 PR。
2. **有两到三周**：选“并发修改 → 版本控制 → 跳转一致性”作为主讲案例，先做可失败的用例，再做 Linux 基线与改造后对照。只有实际得到的结果进入简历。
3. **有四到六周**：补事件对账、双实例恢复和一个配置回滚演示，整理一页决策记录。根据目标岗位选择一次 JVM/SQL 性能分析或一次消息投递深挖。

**面试官视角。** 我仍沿用第一轮的 **78/100 实习项目评分**，评分对象是当前已实现能力与可验证证据。新发现调整了优先级：部署契约、统计口径和发布确认先于缓存提速。能解释一个并发写错误如何发现、为何修法成立，胜过把同一套风险分散到更多服务。最有价值的一场演示是现场改一条规则、观察两个实例生效、核对该版本的点击数，然后在消息恢复后给出对账结果。

**求职者视角。** 给自己的贡献留三件证据：一个修复前会失败的自动化用例，一张标出实验条件的前后对照表，一条说明仍接受何种失败的设计决定。版本化发布、回滚和对账是这里建议新做的能力，完成之后再作为个人项目成果。

## 验证边界

- 固定提交并阅读 Java 源码、SQL 迁移、应用配置、测试、控制台、仪表盘与 CI。源码引用均指向同一版本。
- 本轮实际执行了 MySQL 列元数据查询、Spring 配置加载、真实指标注册与抓取文本检查、控制台列表乱序响应样例。探针仅读取列定义和本地资源，未读取点击明细。
- 并发写覆盖、Webhook 切换竞争、Broker 退回和负载推断分别给出了触发条件与验收办法。本轮没有执行全量回归、Broker 故障演练或当前版本 Linux 压测。第一轮的测试数量沿用其原始环境记录。
