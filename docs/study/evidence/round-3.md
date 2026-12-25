# LinkForge 第三轮研究与作品设计

> 下文的探针用于复现 `03939fa` 的旧行为。修复后的正确结果和 CI 见[开发任务书](development-plan.md#交付状态与合并验证)。

2026-12-02 · LinkForge 3.0.0 · 基准提交 `03939fa` · 中国大陆 Java 后端实习

**一个值得演示的新功能是“投放规则发布前预览，发布后按版本解释点击”。** 运营填入设备、语言和时间，看到哪些变体入选、各占多少权重；发布后发现流量分布异常，可以区分规则变了、消息积压了，还是报表算错了。项目已有路由、报表和控制台，这个功能让原有实现共同解决一个用户问题。首期做到并发修改可控、规则可预览就有独立价值。需要展示更深的数据可靠性时，再接版本归因和对账。[综合决策定稿](decision-report.md) · [四份企业岗位正文与能力对照](round-3-jobs.md)

## 一、三个会改变优先级的实验

| 场景 | 实际结果 | 业务影响 |
| --- | --- | --- |
| 改标题与停用并发 | 在 PATCH 的实际数据库读取后暂停该请求。另一 HTTP 请求停用成功，状态为 0。放行旧 PATCH 后返回 200，状态变为 1，访客 GET 返回 302。同一个合法账号发出两个请求，用同步点控制交错。 | 编辑文案能重新开启投放。应先修写入语义，再决定热读能否省掉权威查询。[短链编辑与启停](../../../src/main/java/com/linkforge/link/service/ShortLinkService.java) |
| 合法变体 A 和 a | 经 REST 创建两个变体，向真实消费事务传入 5 个独立事件，A=2、a=3。HTTP 报表返回 A=5、a=0，总量为 5。实验固定消费输入，跳过随机抽样和消息传输。 | 只验收请求成功和点击总量，运营仍可能误判某个目标没有流量。[消费与报表](../../../src/main/java/com/linkforge/stats/service/ClickStatsService.java) |
| 交换机收件但无匹配队列 | 实际发布器正常返回，独立 RabbitMQ 给出 312 NO_ROUTE；有绑定的对照组收到消息。 | Relay 将发布方法正常返回作为推进 SENT 的依据。修复时要验证数据库状态、重试和最终消费。 |

## 二、重新检查已有“成功”证据

| 检查对象 | 第三轮新增发现 | 影响与下一次验收 |
| --- | --- | --- |
| Outbox 退回 | 在隔离 RabbitMQ 3.13 创建交换机，无匹配绑定。启用 correlated confirm、returns 和 mandatory，调用仓库的实际发布器。Broker 给出 `312 NO_ROUTE`，消息属性 correlationId 为空，发布方法正常返回。增加匹配绑定的对照组收到消息。 | 证实发送端把一次退回当成正常返回；Relay 随后调用 markSent。真实实验覆盖发布器，数据库终态来自调用路径。修复后以同一对照实验断言退回可重试，正常路由成功，再以唯一 eventId 核对消费。[发布器](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/mq/RabbitClickEventPublisher.java#L34) · [Relay](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java#L56) |
| 成功计数 | 将 Mapper 的条件更新结果固定为 0，运行实际 Relay 和 Micrometer 注册表，观察到 `linkforge.outbox.sent = 1`。仓库已有 Mapper 测试证明其他实例已置 SENT 时该更新会返回 0。 | 面板中的发送尝试、Broker 确认、唯一终态转换要分别定义。模拟迟到回写时，唯一状态转换计数应为 0；若保留发送次数，给它独立名称和说明。[更新与计数](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java#L58) · [已有状态保护用例](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/test/java/com/linkforge/stats/OutboxStatusGuardIT.java#L59) |
| 演练的独立性 | `outbox-drill.sh` 用 `/stats.totalClicks` 宣称日汇总追平，然后查 `lf_click_log` 数明细。当前普通统计接口也从该明细表计算 totalClicks。恢复时这两项检查会一起成功，无法独立发现日汇总偏差。仓库另有直接断言 `lf_click_daily` 的幂等测试。 | 给隔离活动准备已知事件及预期分组，分别从去重记录、明细、日汇总、变体桶取数。演练同时保留 SENT 与真实消费两项；人工在测试夹具制造汇总差异时，脚本应能报错。[演练断言](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/scripts/outbox-drill.sh#L89) · [接口读取](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickStatsService.java#L173) · [独立聚合断言](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/test/java/com/linkforge/stats/ClickIdempotencyIT.java#L86) |
| 排障时能看到哪些接口 | 向实际 Micrometer 过滤器输入四个控制器模板。跳转保持 `/r/{code}`，A/B 报表、CSV 导入、租户成员列表三个模板全部变成 `UNKNOWN`。 | 访问量可以计入总数，但这三个接口的延迟无法据此按接口区分。用已注册的 MVC 模板校验有限标签清单；保留未知路径的低基数退路，避免把短码或租户 ID 写成标签。[模板过滤器](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/observability/HttpUriTagAllowList.java#L22) |
| 压测能证明什么 | 脚本准备阶段预热后会重启应用跑各组，L1 随进程重置；wrk 的目标固定为容器到宿主机的地址。Grafana 的 100ms 比例涵盖整个跳转模板，也计入快速拒绝和门禁响应。 | Linux 基线记录实际目标和 JDK，每组启动后分别预热或标记冷启动。负载按预设输入验证状态与 Location，再报成功访问的 P95/P99、错误与预期拒绝。缓存热读、GET 点击写和后台追平分别记录。[压测脚本](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/scripts/bench.sh#L71) · [面板查询](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/ops/observability/grafana/dashboards/linkforge-slo.json#L52) |
| 接口联调与代码评审 | 主 CI 跑 `mvn -B verify`；仓库已有独立 Node 控制台契约脚本。本轮在固定提交的隔离副本执行成功，CI 与 Maven 配置未找到执行它的步骤。A/B 报表已有后端接口，冻结版控制台尚缺对应入口。 | 把现有 Node 契约接入 PR 验证。有实际交付时补一条浏览器路径，覆盖“预览 → 保存 → 冲突提示 → 刷新”，兼顾调用方和服务端。[CI](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/.github/workflows/ci.yml#L23) · [现有前端契约](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/scripts/ui-contract-test.mjs) · [冻结版控制台范围](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/README.md#L268) |
| 报表读取成本与一致性 | 统计控制器为鉴权先调用 detail，详情会加载变体；A/B 服务又单独加载一次变体，并分别读观测桶和主记录。普通统计已用只读 RR 事务；A/B 方法的多次取数没有同一套快照包装。 | 将租户/所有者校验与详情组装分开，继续验证越权访问被拒；复用已有快照方式或按明确规则版本查询。并发替换规则时验证返回的权重、计数与版本属于同一报告口径。额外读取由源码确认，成本待量测。[控制器](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/controller/StatsController.java#L74) · [详情组装](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/service/ShortLinkService.java#L1488) · [A/B 读取](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/stats/service/ClickStatsService.java#L232) |

## 三、把一项功能做到可交付

**用户故事。** 运营想把周一夜间的移动端流量切到新版落地页。她需要预先验证周二凌晨的匹配结果；同事同时停用了这条链接，她需要知道本次修改能否提交。活动复盘时，运营需要知道各版本实际得到的点击。现有规则支持跨午夜窗口、条件筛选和加权抽样；若全部条件都不命中，当前实现回到全量候选集。这条容易出乎使用者预期的规则，就是预览值得做的理由。[候选与回退](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/support/MatchRule.java#L320) · [加权抽样](https://github.com/NorthAdb/LinkForge/blob/03939fab2004f242bc6469ad2c6c2ec6cd29681f/src/main/java/com/linkforge/link/support/VariantPicker.java#L17)

| 增量 | 实现边界与设计决定 | 可被第三方验收的结果 |
| --- | --- | --- |
| 1. 可预览的规则 | 管理端提供只读预览。输入草稿或已发布规则、设备、系统、语言和带时区的时刻。复用生产的匹配逻辑，返回候选、归一化权重、回退原因。多候选随机抽样时展示概率；密码与最终目标策略仍由真实跳转执行。 | 同一组夹具跑预览和实际路由的候选阶段，覆盖跨午夜、无匹配、单候选及权重 1:3。预览不写点击、Outbox、Webhook，不泄露其他租户的配置。 |
| 2. 带版本的发布 | 在事务内按预期版本更新主记录、替换变体、追加最小发布记录（版本、操作者、时间、规则摘要或可还原的配置）。冲突时客户端取得当前版本，供人比较后重试。回滚创建新版本，避免改写原历史。 | 两位成员从同一版本操作，停用成功后迟到编辑无法恢复旧状态；两个实例均遵守定义的生效时限。升级期旧调用方有明确兼容策略，旧缓存无法回填覆盖新版本。 |
| 3. 版本归因与对账 | 在路由当时记录实际版本和变体，并贯穿明细、Outbox、消费与恢复。无版本的旧事件标为历史未知。报表先给租户、短链、版本、时间窗和统计截至时间；客户回调另列投递状态。 | 同一变体键在两个版本中换过目标仍可分别统计。约定截止时间后，已持久化的事件集合与去重集合可比对，汇总按版本及变体守恒。晚到与重投分别展示，原始数据缺失处可见。 |

**建议首个合并请求集中修复“停用与编辑冲突”。** 先定义预期行为和一个原实现会失败的回归，用数据库条件更新或明确的字段更新消除覆盖，并解释兼容选择。第二个合并请求交付预览和共用的候选逻辑。带版本的历史报表、跨实例恢复、依赖升级各自评审。这个拆法能让面试官看到你独立处理并发、接口联调、测试和发布的过程。投入更紧时，可在第一或第二个合并请求完成后收尾。

## 四、已有工作量怎么核实

| 仓库能证明的演进 | 面试时可以追问 | 个人贡献怎样落笔 |
| --- | --- | --- |
| 一组提交先补短链与变体回滚用例，随后把创建写入收进同一事务，并处理详情返回和删除变体。[测试提交](https://github.com/NorthAdb/LinkForge/commit/644dc99) · [实现提交](https://github.com/NorthAdb/LinkForge/commit/cc0fd99) | “同一事务内原子回滚”和“两个事务都成功但写丢更新”差别是什么？ | 是本人负责的部分，可贴差异说明设计和验证；若在继承的代码上工作，先交代起点，再展示自己新补的并发用例和修复。 |
| 另一组提交先覆盖点击记录失败，再在 GET 调用处维持跳转并计量失败，故障脚本随实现同步修改。[测试提交](https://github.com/NorthAdb/LinkForge/commit/e8d460f) · [业务与脚本提交](https://github.com/NorthAdb/LinkForge/commit/e0c567c) | “访客收到 302”以后，哪个环节仍可能没有点击？你怎么解释这部分差额？ | 能拿出本人负责的用例、代码或运行记录，再用第一人称。Git 历史能验证代码演进，不能单独确认面试者身份或投入工时。 |

**作品应保留三个可检查的成果。** 一个回归用例可在改前失败、改后通过；一份决策记录比较权威读取与带版本快照的成本和失效条件；一次固定负载或已知事件集的实验带有提交号、输入、实际结果和剩余限制。从这三件东西，读者能判断你负责了什么、消除了哪种用户损失、为什么接受当前代价。[简历项目栏](../../resume.md) · [演示讲稿](../../demo-talk.md)

## 五、实验复核

[第三轮隔离探针补丁](round-3-probes.patch)包含本轮使用的临时测试，以及 Windows Docker Desktop 上用于 MySQL 的 tmpfs 测试数据目录。补丁只用于复核基准行为，测试中“通过”表示成功观察到当前缺陷。转入正式回归时，将期望改成正确的产品行为。准备独立的 `03939fa` 签出，在其中对本补丁运行 `git apply --check` 和 `git apply`（参数使用补丁的实际路径），再执行：

```powershell
mvn -B '-Dtest=RoundThreeProbeTest,RoundThreeReturnProbeTest,AbReportApplicabilityTest,ShortLinkServiceRedisFailopenTest' test
mvn -B '-Dtest=RoundThreeBusinessProbeTest' test
node scripts/ui-contract-test.mjs
```

第一组在 JDK 21、Docker Desktop 上通过 18 例，其中 15 例是仓库既有用例、3 例是临时探针。第二组在 test profile、隔离 MySQL 8.0 / Redis 7 / RabbitMQ 3.13 和真实 HTTP 服务上通过 2 个业务探针。共 20 例，5 个临时探针用于验证基准行为。Node 静态契约通过。Linux 压测、全量 CI、纯 prod 启动和修复后的重试对账要另行验收。
