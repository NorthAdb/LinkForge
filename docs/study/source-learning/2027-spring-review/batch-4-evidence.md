# 2027 春招项目第四批验收记录

## T12 · 双 Relay 恢复与积压告警

隔离 Linux 启动两个独立发行包进程，使用共享 MySQL 和 RabbitMQ，各有自己的 DB 会话。测试在单条已持久化点击的 Outbox 行上持锁。两个实例都返回确认成功、各向观察队列送一份消息，并在 `markSent` 等同一行锁。此时终止 A，确认其被 SIGKILL；需要时显式结束 A 遗留的 MySQL 会话，再撤掉夹具锁。B 在同一秒内把原 eventId `log-1` 转为 SENT，独占 `sent_total=1`。两份 Broker 消息对应一条去重记录、一次日汇总、一个 A 桶增量和一条 Webhook 投递记录。同秒是夹具的观测粒度。[双 Relay 演练与原始 scrape](https://github.com/NorthAdb/LinkForge/actions/runs/46909166312/job/143563678467)

两个实例可竞争发布，状态回写通过 SQL 条件更新。内部消费按稳定 eventId 去重。Webhook 的真实 HTTP 重试在 `WebhookDeliveryIT.retryableFailuresBackOffThenSentWithStableEventId` 用例验证，多次投递使用同一事件头，接收方据此去重。[全量 Maven 与 Webhook 用例](https://github.com/NorthAdb/LinkForge/actions/runs/46909166312/job/143559570882)

Prometheus 实际触发 `LinkForgeOutboxPendingTooOld` 时，按创建时间查 PENDING 行，找到 `log-1`、尝试次数 0、年龄 131 秒。恢复后，Outbox Pending 为 0。Webhook Pending=1 时最老年龄为 31 秒，Failed=0；夹具切到 FAILED 后 Failed=1，Pending 和最老年龄归 0。短时移走夹具的 Webhook 表使数据库采样失败，Prometheus 仍抓到上次数据，采样时间停在 `1796224028`，出现 `LinkForgeBacklogSampleStalled`；恢复表后时间推进到 `1796224120`。看板分别读取失败 Gauge、最老年龄及上次成功采样时间。多个实例对同一 DB 的积压是重复观测，可按实例检查新鲜度。[Prometheus 告警和排障证据](https://github.com/NorthAdb/LinkForge/actions/runs/46909166312#artifacts)

按告警定位时，在目标环境查询最老未处理记录，然后以 eventId 查 Outbox、去重与 Webhook 事件。发现采样停滞时先检查数据库连接、权限与调度，核对时间戳是否恢复推进。

```sql
SELECT event_id, status, attempts, next_attempt_at, created_at
FROM lf_outbox
WHERE status = 'PENDING'
ORDER BY created_at LIMIT 20;
```

夹具早期使用管理端缓存队列计数，后改为 Broker 直接查询。另一次已确认两份投递，但断言误查分桶表的 `code` 列；改用 `link_id` 后整段演练完成。[早期失败日志](https://github.com/NorthAdb/LinkForge/actions/runs/46883820133/job/143473644989)

## T13 · 同机性能与慢库峰值

`03939fa` 和 `bf25a2b` 在同一 Ubuntu 24.04 runner 上各跑三次，单组并发 10、预热 100、采样 500。六组各 1500/1500 状态与 Location 正确。新版本每请求读主记录，连接池等待采样峰值在常规组均为 0。双实例短时锁住各版 SingleFlight 的读表时，每实例 15 次 follower 超时、10 个 SQL 等待峰值。保留权威状态读取和版本化快照。[对照数据与复跑命令](../../bench.md#2027-春招--同机跳转对照) · [性能作业](https://github.com/NorthAdb/LinkForge/actions/runs/46880120522/job/143460524700)

该运行的性能作业通过，同轮的双 Relay 作业失败。双 Relay 后续在第四批验收提交 `26552b3` 和主线交付提交 `37af7e4` 通过。[同轮双 Relay 日志](https://github.com/NorthAdb/LinkForge/actions/runs/46880120522/job/143460524709) · [第四批 CI](https://github.com/NorthAdb/LinkForge/actions/runs/46911239107/job/143571917097) · [主线 CI](https://github.com/NorthAdb/LinkForge/actions/runs/46917056577/job/143592624355)
