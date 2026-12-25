# 指标参考

LinkForge 通过 Micrometer 暴露运行时指标，支持 `/actuator/metrics/**`（JWT 鉴权）与 `/actuator/prometheus`（独立抓取令牌，fail-closed 401）。全部指标附带公共标签 `application="linkforge"`，且严格禁止高基数业务标签（不含短码、URL、域名、IP、用户 ID 或 Key ID）。

| 领域 | 指标名称与标签 | 说明 |
|------|----------------|------|
| **跳转与点击** | `linkforge.links.created` | 短链创建成功计数 |
| | `linkforge.redirects` | 成功执行 302 跳转计数 |
| | `linkforge.click.skipped{reason=prefetch\|preview_bot}` | 被非人流量过滤器跳过的点击计数（仍正常 302） |
| | `linkforge.click.record.failopen` | 点击落库异常但主链路 302 正常放行的 fail-open 计数 |
| **限流与会话安全** | `linkforge.ratelimit.rejected{entry}` | 各入口被滑动窗口限流拒绝的请求数（`entry` 枚举：`register`、`login`、`login_account`、`refresh`、`logout`、`accept-invitation`、`create`、`import`、`redirect`） |
| | `linkforge.ratelimit.failopen{reason=error\|null}` | Redis 异常导致限流降级放行的计数（同时覆盖滑动窗口 `sliding_window.lua` 与 API Key 自然日固定窗口 `fixed_window.lua` 限流器） |
| | `linkforge.refresh.reuse_kill` | 检测到已轮换 Refresh Token 超宽限期重用并触发整族吊销的安全计数 |
| **Bloom 过滤器** | `linkforge.bloom.rejected` | Bloom 判定不存在直接短路 404 的请求数 |
| | `linkforge.bloom.loaded` / `.loadfailed` | 启动初始化播种成功 / 失败计数 |
| | `linkforge.bloom.publish{result=ok\|error}` | 通过 Redis pub/sub 广播新短码的结果 |
| | `linkforge.bloom.subscribe.put` / `.malformed` | 订阅到远端新短码并写入本地 Bloom / 丢弃畸形广播消息的计数 |
| | `linkforge.bloom.rebuild{result=ok\|busy\|error}` | 定时或手动旁路重建的结果计数 |
| **缓存与 SingleFlight** | `linkforge.snapshot.l1{result=hit\|miss}` | 不可变 `(linkId, linkVersion)` 路由快照 Caffeine L1 缓存命中 / 未命中计数 |
| | `linkforge.singleflight.loads` / `.shared` / `.timeout` | 并发合并回源：领头加载 / 跟随共享 / 等待超时独立回源 |
| | `linkforge.cache.absent.hit` / `.put` | Redis 空值缓存命中 / 写入计数 |
| | `linkforge.l1.hit` / `.miss` | 本进程 Caffeine L1 缓存命中 / 未命中计数（单实例视角） |
| | `linkforge.cache.l2{result=hit\|miss}` | Redis L2 缓存命中 / 未命中计数 |
| | `linkforge.l1.invalidate.publish{result=ok\|error}` / `.remote` / `.malformed` | L1 失效广播发布结果 / 收到远端失效剔除本地缓存 / 丢弃畸形广播计数 |
| | `linkforge.cache.failopen{op=l2_get\|l2_set\|l2_delete\|idem_get\|absent_mark\|absent_clear}` | Redis 故障时缓存或旧幂等读路径 fail-open 计数 |
| **安全门禁与密码链** | `linkforge.phishing.gate{action,stage}` | 域名名单门禁触发（`BLOCK`/`WARN`，建链或跳转阶段） |
| | `linkforge.phishing.continue` | 访客在 WARN 警示页点击继续访问的计数 |
| | `linkforge.phishing.reload{result}` | 本地域名名单文件热加载结果 |
| | `linkforge.phishing.rules{level}` *(Gauge)* | 当前生效的拦截 / 警示域名规则数 |
| | `linkforge.malicious.feed.sync{result}` / `.hosts` *(Gauge)* / `.last_success` *(Gauge)* | URLhaus 恶意域名源同步结果、当前生效主机条数及最近成功应用时间戳 |
| | `linkforge.link.unlock{result=ok\|bad_password\|rate_limited}` | 密码短链解锁结果 |
| | `linkforge.link.locked` | 访客命中密码拦截页计数 |
| **API Key** | `linkforge.apikey.auth{result=ok\|invalid\|revoked\|ambiguous}` | API Key 鉴权结果 |
| | `linkforge.apikey.quota.rejected{window}` | API Key 分钟滑窗或自然日配额拒绝计数 |
| **Outbox 与 Webhook** | `linkforge.outbox.sent` / `.failed` | Outbox 事件成功投递 / 达到最大重试失败计数 |
| | `linkforge.outbox.pending` *(Gauge)* | 当前待投递与租约中 Outbox 行数（`PENDING + PROCESSING`，每 15s 后台采样） |
| | `linkforge.webhook.pending` / `.failed` *(Gauge)* | 待投递与租约中（`PENDING + PROCESSING`）/ 失败的 Webhook 行数 |
| | `linkforge.webhook.delivery{result}` / `.enqueued` / `.blocked` / `.enqueue.failed{reason}` / `.relay.skipped{reason}` | Webhook 入队、SSRF 拦截、投递与跳过状态 |
| | `linkforge.webhook.aggregate.flush{result=ok\|partial\|error}` | Webhook 聚合摘要冲刷结果 |
| | `linkforge_outbox_oldest_pending_seconds` / `linkforge_webhook_oldest_pending_seconds` *(Prometheus Gauge)* | 最老待处理（含 `PROCESSING` 租约中）Outbox / Webhook 的积压秒数 |
| | `linkforge_backlog_sampled_timestamp_seconds` *(Prometheus Gauge)* | 最近一次成功采样积压指标的 Unix 时间戳（用于告警防假死） |
| **HTTP 与运行时** | `http.server.requests` | Spring Boot 内置 HTTP 延迟（开启 percentile 直方图与 SLO 桶）；经 `HttpUriTagAllowList` 全量覆盖所有受管 Spring MVC 接口模板路径并保持 `/r/{code}`、`/r/{code}/unlock` 参数化，未登记或原始路径统一折叠为 `UNKNOWN` 防止高基数 |
| | `hikaricp.*` / `jvm.*` | 数据库连接池与 JVM 内存/线程/GC 指标 |

> 监控栈启动、Grafana 看板截图与积压告警配置见 [可观测性指南](../guides/observability.md)。
