# 05 · 点击异步管线：Outbox 租约认领与 RabbitMQ 可靠投递

> **返回总览**：[00-全景学习地图与128题映射.md](00-全景学习地图与128题映射.md) ｜ **上一章**：[04-批量导入、物料生成与安全门禁策略.md](04-批量导入、物料生成与安全门禁策略.md) ｜ **下一章**：[06-幂等消费、统计口径分层、对账自愈与流式导出.md](06-幂等消费、统计口径分层、对账自愈与流式导出.md)  
> **联动仓库产品文档**：[点击统计与 Outbox 管道](../../architecture/click-outbox-pipeline.md) ｜ [运维、迁移与故障演练](../../guides/operations-and-drills.md) ｜ [RabbitMQ 升级与冷恢复验收](../evidence/batch-5-evidence.md)  
> **本章串联基础题**：`MQ-01/02/03/04/05/08/09/10/11/12~18` · `MySQL-06/10/11/15/16/20` · `Spring-05/06/16` · `Dist-01/02/11/12/13/14` · `Redis-11`

---

## 一、异步点击管道全景数据流

![点击异步管线：Outbox 租约、幂等聚合与对账闭环](diagrams/04-outbox-mq-reconcile-pipeline.svg)

> **交互原图**（点击节点查看对应源码行号与数据流说明）：[04-outbox-mq-reconcile-pipeline.html](diagrams/04-outbox-mq-reconcile-pipeline.html)

这一章和下一章合在一起，是 LinkForge 在大厂面试中**最能拉开差距的硬核工程板块**——完整落地了 **Transactional Outbox + `FOR UPDATE SKIP LOCKED` 租约认领 + RabbitMQ Confirm/Return + 幂等消费 + 有界窗口对账** 的最终一致性闭环。

---

## 二、为什么热路径绝不直连 RabbitMQ？（联动 `MQ-01/11`、`Spring-06`、`Dist-13/14`）

如果在 `GET /r/{code}` 里直接调用 `rabbitTemplate.convertAndSend()`，无论写在 DB 事务内还是事务外都会踩中经典双写坑：
- **放事务内**：RabbitMQ 抖动 2 秒就会拖住 MySQL 事务连接 2 秒，HikariCP 连接池瞬间耗尽雪崩；若 MQ 发出后事务回滚，还会制造“幽灵点击”（`Spring-06`、`MQ-11`）。
- **放事务外**：DB 提交后、发 MQ 前进程被杀或 MQ 停服，点击事件永久丢失。
- **为什么也不用 Seata / RocketMQ 事务消息？（`Dist-13`、`MQ-16~18`）**：Seata 重且引入全局锁协调器；RocketMQ 半事务消息强绑定单一 MQ。**Transactional Outbox** 只依赖已有的 MySQL 本地 ACID 事务，基础设施最简单、与具体 MQ 完全解耦！

---

## 三、热路径记账：非人过滤 + 同事务双写 + 事务外 Fail-Open（联动 `Spring-05`、`MySQL-10`、`Dist-12`）

- **源码坐标**：[ClickFilter.java](../../../src/main/java/com/linkforge/link/support/ClickFilter.java)、[ClickRecordService.java](../../../src/main/java/com/linkforge/stats/service/ClickRecordService.java)、[RedirectResolutionService.java](../../../src/main/java/com/linkforge/link/service/RedirectResolutionService.java#L76-L93)

1. **非人点击过滤（`ClickFilter`）**：
   - `HEAD` 探测请求、浏览器/IM 预取头（`Sec-Purpose: prefetch`、`Purpose: prefetch`、`X-Moz: prefetch` 等）以及 **21 个具名预览 Bot**（Slackbot、Twitterbot、Discordbot、TelegramBot、Googlebot 等）照常获得 302 跳转，但跳过全部写库、Outbox 与 Webhook，只递增 `linkforge.click.skipped{reason=...}`，防止聊天软件粘贴链接刷出假点击。
2. **同事务写入（`ClickRecordService.recordClick()`）**：
   - 在同一个 `@Transactional` 内写入：
     1. `lf_click_log`（受 `LINKFORGE_SYNC_CLICK_ENABLED` 控制，默认开启），固化跳转当下生效的 `link_version` 与 `variant`（后续修改规则绝不污染历史归因）；
     2. `lf_outbox`（`status = 'PENDING'`，`attempts = 0`）：同步写开启时 `event_id = "log-" + logRow.getId()`（与对账脚本去重键对齐）；纯 Outbox 模式下生成稳定 UUID（消费端幂等回填 `lf_click_log`）。
   - 同时对 `ip`（64）、`user_agent`（512）、`referer`（512）严格截断，防止超长异常 Header 触发 SQL 截断报错。
3. **事务外捕获 `DataAccessException`（`Spring-05`、`Dist-12`）**：
   - `ClickRecordService` 独立成 Bean（规避同类自调用导致 `@Transactional` 失效），调用方 `RedirectResolutionService` 在事务边界**外部**捕获 `DataAccessException`，递增 `linkforge.click.record.failopen` 后**照常返回 302**——既保证事务异常时彻底回滚无半提交，又确保 MySQL 只读故障下短链依然可跳转！

---

## 四、多实例 Outbox Relay：`FOR UPDATE SKIP LOCKED` 租约认领与多批排空（联动 `MySQL-06/15/16`、`Spring-06`、`Dist-02/11/14`、`Redis-11`）

- **源码坐标**：[ClickOutboxRelay.java](../../../src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java)、[OutboxMapper.java](../../../src/main/java/com/linkforge/stats/mapper/OutboxMapper.java)、[V23__p2_lease_and_indexes.sql](../../../src/main/resources/db/migration/V23__p2_lease_and_indexes.sql)

### 4.1 为什么用 MySQL `FOR UPDATE SKIP LOCKED` 租约认领，而不是 Redis 分布式锁？
如果只用普通 `SELECT ... WHERE status='PENDING' LIMIT 100`，部署 2 个 LinkForge 实例时，两台机器会同时扫到一模一样的 100 行，制造双倍无效 MQ 流量与更新锁冲突；如果引 Redis 分布式锁又会退化成单机串行，还多了一层锁失效/续期风险（`Redis-11`）。

LinkForge 在 Flyway V23 给 `lf_outbox` 加上了 `locked_until` 列与复合索引 `idx_outbox_status_lock (status, locked_until, id)`，实现了教科书级的**短事务租约认领**：
1. **阶段 1（短事务认领，`TransactionTemplate`）**：
   - 执行 `SELECT ... FROM lf_outbox WHERE (status = 'PENDING' AND ...) OR (status = 'PROCESSING' AND locked_until <= NOW()) ORDER BY id LIMIT #{limit} FOR UPDATE SKIP LOCKED`；
   - 把认领到的行原子更新为 `status = 'PROCESSING'` 且 `locked_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND)`（默认 `60s`，**严格采用数据库时钟 `NOW()` 防多机 JVM 时钟漂移**，`Dist-02`）；
   - **立即提交事务释放所有数据库行锁！**（严守 `Spring-06`：绝不持锁发 MQ！）
2. **阶段 2（事务外发 MQ + 条件回写）**：
   - 多实例并行认领完全不同的批次，零等待、零互抢；
   - 若某实例认领后崩溃（`kill -9`），60 秒后租约过期，其他存活实例自动回收重投；
   - 确认发布成功后条件更新 `WHERE id = ? AND status = 'PROCESSING'` 标为 `SENT` 并清空 `locked_until = NULL`。
3. **单周期有界多批排空（`MQ-09`）**：
   - `relay()` 默认每 2 秒触发，单轮循环认领最多 `LINKFORGE_MQ_RELAY_MAX_BATCHES_PER_TICK`（默认 **20 批 × 100 条 = 2,000 条/轮**），直到某批不足 100 条说明已追平，彻底解决 MQ 恢复后“单周期只消化 100 条”的慢追赶瓶颈！
4. **指数退避 + `FAILED` 封顶（`Dist-11`）**：
   - 发送失败时 `markRetry()` 按 `min(60, 1L << min(attempts, 6))`（`1s → 2s → 4s → ... → 60s`）写 `next_attempt_at` 并回退为 `PENDING`；
   - 达到 `LINKFORGE_MQ_RELAY_MAX_ATTEMPTS`（默认 30 次）标记 `FAILED` 并递增 `linkforge.outbox.failed` 触发告警，支持运维修好故障后人工 SQL 重置为 `PENDING` 重放。

---

## 五、RabbitMQ 拓扑与「Confirm + Mandatory Return」双重确认（联动 `MQ-03/04/05/08/10/11`）

- **源码坐标**：[RabbitMqConfig.java](../../../src/main/java/com/linkforge/config/RabbitMqConfig.java)、[RabbitClickEventPublisher.java](../../../src/main/java/com/linkforge/stats/mq/RabbitClickEventPublisher.java)

1. **持久化拓扑与 DLX（`MQ-03/04/08`）**：
   - `TopicExchange(linkforge.click.exchange, durable=true)` → `routingKey = click.recorded` → 持久化队列 `linkforge.click.queue`（绑定死信交换机 `linkforge.click.dlx` → 死信队列 `linkforge.click.dlq`）；
   - 注入 Spring `ObjectMapper` 到 `Jackson2JsonMessageConverter` 解决 `LocalDateTime` 反序列化死信坑（`MQ-11`）。
2. **为什么光开 Publisher Confirm 还不够，必须叠加 Mandatory Return？（`MQ-05` 必考陷阱！）**
   - RabbitMQ 的 **Publisher Confirm** 只证明消息到达了 **Exchange**；如果 RoutingKey 写错或队列被误删，消息在 Exchange 处会被静默丢弃，Broker 依然给你回 **ACK**！
   - `RabbitClickEventPublisher` 同时启用 `publisher-confirm-type: correlated` + `publisher-returns: true` + `mandatory: true`：**只有当 Confirm 收到 ACK（5 秒超时保护）且未触发 `ReturnCallback`（无退回）时，才认定发布成功**；任何 NACK、退回或超时都抛异常让 Outbox Relay 保留并退避重试（CI `dual-relay` 演练专门注入过路由退回验证！）。
3. **已投递行归档清理（`MySQL-20`）**：
   - [SentRowCleanup.java](../../../src/main/java/com/linkforge/retention/SentRowCleanup.java) 定时按批删除早于 7 天（`LINKFORGE_SENT_RETENTION_DAYS`）的 `SENT` 行，严守绝不删除 `PENDING`/`PROCESSING`/`FAILED` 行，防止 `lf_outbox` 无限膨胀拖慢索引。
4. **RabbitMQ 4.4.1 升级与演进对照（`MQ-10`、`MQ-12~15`）**：
   - 仓库内提供并由 CI `rabbit-migration` 实跑验证了 `3.13 → 4.2.9 → 4.4.1` 保留数据卷升级与冷恢复路径；
   - **百倍流量演进**：当日点击量跨过千万/亿级、MySQL 轮询成为瓶颈时，只需把 Relay 换成 **Debezium/Canal 读 Binlog（CDC，`MySQL-10`）**，下游 MQ 切 **Kafka（`MQ-12~15`）** 写入 Flink/ClickHouse 即可平滑扩容。

---

## 六、面试怎么讲与自检清单

### 30 秒口述版
> 为解耦 302 跳转与异步统计，我落地了完整的 Transactional Outbox 管道：热路径先过滤 `HEAD`/预取/21 种预览 Bot，再在独立事务 Bean 里同事务写 `lf_click_log` 和 `lf_outbox(PENDING)`，并在事务外捕获 `DataAccessException` 做 Fail-Open 放行；后台 `ClickOutboxRelay` 用 `TransactionTemplate` 短事务执行 `FOR UPDATE SKIP LOCKED` 按数据库时钟认领 60 秒租约后立即提交释放行锁，在事务外带 **Publisher Confirm + Mandatory Return** 双重确认发往 RabbitMQ，单轮最多排空 20 批，失败指数退避，并有 `SentRowCleanup` 清理 7 天历史 `SENT` 行。

### 高频连环追问（3 题）
1. **如果 Relay 发完 RabbitMQ、Broker 也回了 ACK，但在执行 `markSent()` 更新数据库前一瞬间进程宕机了怎么办？**
   - 答：60 秒租约到期后，其他实例会把这行 `PROCESSING` 记录重新认领并再发一次 RabbitMQ（At-Least-Once 至少一次投递）。下游 `ClickEventConsumer` 通过同事务写入 `lf_consumed_event(UNIQUE event_id)` 做幂等拦截，确保聚合结果精确只加一次（详见第 06 章）。
2. **为什么不用 RabbitMQ 死信队列 TTL 来做 Outbox 失败重试延迟？**
   - 答：队列级/消息级 TTL 在不同退避时长（`1s, 2s, 4s...60s`）混放时会触发 **TTL 队头阻塞**（`MQ-08`），且 Outbox 本身就是 MySQL 表，直接用 `next_attempt_at` + 索引扫描即可零成本实现精确指数退避。
3. **你们 CI 里的 `dual-relay` 演练验证了什么？**
   - 答：真实启动双实例并发争抢同一批 Outbox 行，验证 `FOR UPDATE SKIP LOCKED` 下每条消息无遗漏、双发重放后聚合计数精确不重复，且验证了路由退回（ReturnCallback）与重启恢复闭环（详见第 09 章）。

### 源码自检清单
- [ ] 阅读 [ClickOutboxRelay.java](../../../src/main/java/com/linkforge/stats/service/ClickOutboxRelay.java#L59-L127)，画出 `claimBatch` 短事务边界与 `relay` 多批循环。
- [ ] 阅读 [RabbitClickEventPublisher.java](../../../src/main/java/com/linkforge/stats/mq/RabbitClickEventPublisher.java)，核对 Confirm + Return 双重确认逻辑。
- [ ] 阅读 [OutboxMapper.java](../../../src/main/java/com/linkforge/stats/mapper/OutboxMapper.java)，确认 `FOR UPDATE SKIP LOCKED` 与 `WHERE id = ? AND status = 'PROCESSING'` 条件守卫。
