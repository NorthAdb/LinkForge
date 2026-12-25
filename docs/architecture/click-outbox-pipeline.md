# 点击统计与 Transactional Outbox 管道

LinkForge 将 302 跳转与异步点击统计、维度聚合、Webhook 投递彻底解耦，确保消息队列抖动、消费者故障或统计写库异常均不阻断主链路跳转。

---

## 1. 端到端数据流

```mermaid
flowchart LR
    GET["GET /r/{code}"] --> TX["同一 MySQL 事务"]
    TX --> LOG[("lf_click_log\n(同步明细, 可选)")]
    TX --> OUT[("lf_outbox\n(status=PENDING)")]
    OUT -->|"定时批量扫描"| RELAY["ClickOutboxRelay"]
    RELAY -->|"Publisher Confirm\n+ Mandatory Return"| MQ{{"RabbitMQ 4.4.1\nlinkforge.click.exchange"}}
    MQ --> CONS["ClickEventConsumer"]
    MQ -.->|"消费失败"| DLQ{{"linkforge.click.dlq"}}
    CONS -->|"同事务幂等去重"| DEDUP[("lf_consumed_event\n(UNIQUE event_id)")]
    CONS --> DAILY[("lf_click_daily")]
    CONS --> DIM[("lf_click_dim_daily\n(device/referer/os/browser/variant)")]
    CONS --> WH[("lf_webhook_delivery\n/ agg_buffer")]
    LOG -->|"仅 sync 开启时\n有界窗口安全网"| REC["ClickLogReconciler"]
    REC --> DAILY
```

---

## 2. 热路径落库与 Fail-Open 保障

- **同事务写入**：符合统计条件的 `GET /r/{code}` 在构造 302 响应前调用 `ClickRecordService.recordClick()`，在同一 MySQL 事务内写入：
  1. 同步点击明细 `lf_click_log`（受 `LINKFORGE_SYNC_CLICK_ENABLED` 控制，默认开启），记录实际生效的 `link_version` 与所选 `variant`；
  2. Outbox 待投递事件 `lf_outbox`（`status = 'PENDING'`，携带稳定 UUID `event_id`、实际版本与变体）。
- **主链路不直连 MQ**：热路径零 RabbitMQ 网络 I/O，MQ 停服时点击事件完整留存 `lf_outbox`。
- **点击记账 Fail-Open**：`RedirectResolutionService` 在 `recordClick` 事务外捕获 `DataAccessException`（确保事务干净回滚无半提交），递增 `linkforge.click.record.failopen` 指标后照常返回已确定的 302 跳转（MySQL 只读故障下主链路仍可用）。
- **非人点击过滤**：`HEAD` 探测、浏览器/IM 预取请求（`Sec-Purpose: prefetch` 等）以及 21 个具名预览 Bot（Slackbot、Twitterbot、Googlebot 等）照常获得 302，但全链路跳过写库、Outbox 与 Webhook，仅记 `linkforge.click.skipped{reason=...}`。

---

## 3. Outbox Relay 租约认领与有界多批排空

- **多实例 `FOR UPDATE SKIP LOCKED` 租约认领（Flyway V23）**：`lf_outbox` 新增 `locked_until` 列与复合索引 `idx_outbox_status_lock (status, locked_until, id)`。`ClickOutboxRelay` 在短事务（`TransactionTemplate`）中以 `FOR UPDATE SKIP LOCKED` 扫描到期 `PENDING` 行及租约已过期的 `PROCESSING` 行，使用数据库时钟 `DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND)`（`LINKFORGE_MQ_RELAY_LEASE_SECONDS`，默认 `60s`）原子标记为 `PROCESSING` 并立即提交释放行锁，随后在数据库事务外执行 MQ 发布。多实例并发扫描互不抢占同一批次，实例崩溃后过期租约可自动回收重投。
- **单周期有界多批排空**：`ClickOutboxRelay` 按 `LINKFORGE_MQ_RELAY_FIXED_DELAY_MS`（默认 2s）触发，每轮按 `LINKFORGE_MQ_RELAY_BATCH_SIZE`（默认 100）连续认领并排空直至不满一批或达到 `LINKFORGE_MQ_RELAY_MAX_BATCHES_PER_TICK`（默认 `20` 批，单轮最高 2,000 条），彻底解除单周期 1 批的人工吞吐上限。
- **Confirm + Return 双重确认与状态守卫**：发布至 `linkforge.click.exchange` 时启用 RabbitMQ Correlated Publisher Confirm 与 Mandatory Return。**仅当 Broker 返回 ACK 且未触发 ReturnCallback（路由不可达）** 时，才以 `WHERE id = ? AND status = 'PROCESSING'` 条件更新标记为 `SENT` 并清空 `locked_until = NULL`。
- **指数退避、死信与积压观测**：遇到 NACK、路由退回或确认超时（5s），按 `2^n` 秒（上限 60s）退避重试并清回 `PENDING`；超过 `LINKFORGE_MQ_RELAY_MAX_ATTEMPTS`（默认 30）标记为 `FAILED` 并上报 `linkforge.outbox.failed`，支持人工 SQL 重置为 `PENDING` 重放。`BacklogGauges` 统计待处理条数与最老积压年龄时同时计入 `status IN ('PENDING', 'PROCESSING')`，防止租约中或崩溃待回收行造成积压指标假零抖动。
- **已投递行自动清理**：`SentRowCleanup` 定期按批删除早于 `LINKFORGE_SENT_RETENTION_DAYS`（默认 7 天，`<=0` 关闭）的 `SENT` 行（`lf_outbox` 按 DB 时钟，`lf_webhook_delivery` 按 JVM 时钟），绝不删除 `PENDING` / `PROCESSING` / `FAILED` 行。

---

## 4. 幂等消费、维度聚合与 Webhook 联动

- **至少一次投递 + 精确一次聚合**：多实例 Relay 或 Broker 重投均可能导致同一事件重复到达消费者。`ClickEventConsumer` 在同一数据库事务中先尝试插入 `lf_consumed_event(event_id)`（唯一索引冲突即视为重复并安全跳过），再更新聚合与投递表；异常消息经死信队列 `linkforge.click.dlq` 隔离。
- **关闭同步写时的明细回填**：当关闭 `LINKFORGE_SYNC_CLICK_ENABLED=false`（纯 Outbox 模式）以换取更高跳转写入吞吐时，消费者会自动为 UUID 事件幂等回填 `lf_click_log`，保障明细、UV 与按版本归因最终一致。
- **多维预聚合**：消费者在幂等事务内解析轻量确定性 UA / Referer 规则，累加 `lf_click_dim_daily` 的 `device`、`referer_host`、`os`、`browser` 及 `variant`（仅存在变体时写入，排序规则大小写敏感）维度桶，302 热路径零解析开销。
- **Webhook 入队与聚合摘要**：
  - `PER_CLICK` 模式在同一消费事务内写入 `lf_webhook_delivery(PENDING)`，由独立调度线程池中的 Webhook Relay 负责出站（不阻塞 Outbox Relay）。
  - `AGGREGATE` 模式写入 `lf_webhook_agg_buffer`，按时间窗（默认 60s）或点击阈值（默认 100）双触发封窗，在单事务内锁定缓冲行、通过 `lf_webhook_flush_state` 分配单调递增 `flush_seq` 生成 `digest-{endpointId}-{windowStart}-{seq}` 投递行（超 500 桶自动续篇 `-partN`，迟到点击并入下窗标记 `late:true`）并删除已锁定缓冲行。

---

## 5. 有界窗口对账安全网（`ClickLogReconciler`）

- 当同步明细写与异步管道同时开启时，`ClickLogReconciler`（默认 30s 轮询）作为安全网，补齐极少数尚未被消费聚合的旧格式无 `event_id` 同步日志行；纯 Outbox 模式下无需运行。
- **有界回看与索引驱动（Flyway V22）**：
  - 通过 `linkforge.mq.reconcile-lookback-hours`（环境变量 `LINKFORGE_MQ_RECONCILE_LOOKBACK_HOURS`，默认 **`168`** 小时 / 7 天；`<=0` 自动回退 168）限定每次扫描的时间下界 `cutoff`；
  - 查询语句 `WHERE l.event_id IS NULL AND l.clicked_at >= #{cutoff} AND NOT EXISTS (SELECT 1 FROM lf_consumed_event c WHERE c.event_id = CONCAT('log-', l.id)) ORDER BY l.clicked_at ASC, l.id ASC LIMIT 500` 直接走 Flyway V22 复合索引 `idx_click_log_event_clicked_id (event_id, clicked_at, id)`，零 filesort、避免历史大表全表扫描。

---

## 6. 统计查询一致性分层与独立对账

| 接口 | 数据来源 | 一致性语义与性能设计 |
|------|----------|----------------------|
| `GET /api/links/{code}/stats` | `lf_click_log` | 在同一可重复读快照事务内读取窗口总量、按天序列与精确 IP 去重 UV，单次响应内部严格自洽；由 Flyway V23 覆盖索引 `idx_click_log_link_time_ip (link_id, clicked_at, ip)` 支撑免回表聚合 |
| `GET /api/links/{code}/stats/breakdown` | `lf_click_dim_daily` | 异步预聚合表，**最终一致**（口径为点击数，非 UV；短暂落后于刚发生的明细属预期设计） |
| `GET /api/links/{code}/stats/versions` | `lf_click_log` | 按跳转当下落盘的实际 `link_version` 与 `variant` 归因；后续修改或回滚规则不改变历史归因 |
| `GET /api/links/{code}/stats/ab-report` | `lf_click_dim_daily` + 当前变体配置 | 卡方拟合优度诊断；若含条件路由、窗口内替换过配置（或存在孤儿桶）、历史不可证或变体 <2 条，返回 `NOT_APPLICABLE` + 理由码 |
| `GET /api/links/{code}/clicks/export` | `lf_click_log` | 基于 `StreamingResponseBody` 按 1,000 行游标分批流式写出 CSV（上限 10 万行），前置索引溢出探测 `probeExportOverflow` 决定 `X-Export-Truncated` 响应头，保留 UTF-8 BOM 与电子表格公式中和，消除堆内存 OOM 风险 |

- **`lf_click_daily` 的对账定位**：`lf_click_daily` 由异步消费者（`ClickStatsService.consume`）与 `ClickLogReconciler` 维护，服务于幂等消费核验、对账演练脚本与故障恢复验收（不再作为交互统计读表，已清理无用 `selectRange` 查询）。

> 离线/CI 核对请使用独立对账脚本 `scripts/reconcile-clicks.mjs`（见 [运维与故障演练指南](../guides/operations-and-drills.md)）。
