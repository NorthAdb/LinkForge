# 配置参考

所有口令与加密密钥均仅通过环境变量注入，代码中无硬编码默认值；本地开发示例见仓库根目录 [`.env.example`](../../.env.example)。

---

## 1. 必填配置（缺失无法启动）

| 环境变量 | 说明 |
|----------|------|
| `SPRING_DATASOURCE_PASSWORD` | MySQL 连接密码 |
| `SPRING_RABBITMQ_PASSWORD` | RabbitMQ 连接密码 |
| `JWT_SECRET` | JWT HMAC 签名密钥（≥32 字符，同时用于派生密码短链解锁 Cookie 密钥与默认 QR 分享密钥） |
| `LINKFORGE_BOOTSTRAP_PASSWORD` | 首次启动自动创建引导账号所需的管理员口令（已有账号且设 `LINKFORGE_BOOTSTRAP_ENABLED=false` 时可省略） |

---

## 2. 认证、会话与多租户

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `LINKFORGE_BOOTSTRAP_ENABLED` | `true` | 是否在启动时幂等写入演示租户与引导管理员 |
| `LINKFORGE_BOOTSTRAP_TENANT` | `demo` | 引导租户名 |
| `LINKFORGE_BOOTSTRAP_USERNAME` | `admin` | 引导管理员用户名 |
| `JWT_EXPIRE_HOURS` | `1` | Access Token 有效期（小时） |
| `LINKFORGE_REFRESH_EXPIRE_DAYS` | `30` | Refresh Token 有效期（天，轮换滑动续期） |
| `LINKFORGE_INVITATION_EXPIRE_DAYS` | `7` | 租户一次性邀请有效期（天） |

---

## 3. 限流、上传与网络

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `LINKFORGE_TRUST_XFF` | `false` | 是否信任 `X-Forwarded-For`（**仅可信反代后开启**；开启时取最右侧非空合法 IP 字面量并限长 64） |
| `LINKFORGE_REGISTER_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 注册限流（按 IP） |
| `LINKFORGE_LOGIN_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 登录限流 IP 桶 |
| `LINKFORGE_LOGIN_ACCOUNT_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 登录限流账号桶（租户+用户名，双桶任一满即 429） |
| `LINKFORGE_REFRESH_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 刷新令牌限流（按 IP） |
| `LINKFORGE_LOGOUT_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 登出限流（按 IP） |
| `LINKFORGE_ACCEPT_INVITATION_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `600` | 接受邀请限流（按 IP） |
| `LINKFORGE_CREATE_RATE_MAX` / `_WINDOW_SECONDS` | `30` / `60` | 单条创建短链限流（按用户） |
| `LINKFORGE_IMPORT_RATE_MAX` / `_WINDOW_SECONDS` | `5` / `60` | 批量 CSV 导入限流（按用户，整次请求计 1 次，不占创建配额） |
| `LINKFORGE_REDIRECT_RATE_MAX` / `_WINDOW_SECONDS` | `300` / `60` | 公开跳转限流（按 IP） |
| `spring.servlet.multipart.max-file-size` / `max-request-size` | `256KB` / `512KB` | CSV 批量导入上传体积上限（超出返回 400） |

---

## 4. 跳转读路径、Bloom 与缓存

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `LINKFORGE_BLOOM_ENABLED` | `true` | 是否启用进程内 Guava Bloom 过滤器前置防穿透 |
| `LINKFORGE_BLOOM_EXPECTED_INSERTIONS` / `_FPP` | `100000` / `0.0001` | Bloom 预期容量与误判率 |
| `LINKFORGE_BLOOM_REBUILD_ENABLED` / `_REBUILD_INTERVAL_MS` | `true` / `86400000` | Bloom 双缓冲原子重建开关与定时周期（默认 24h） |
| `LINKFORGE_ADMIN_OPS_TOKEN` | 空 | 平台运维凭证：`POST /api/admin/bloom/rebuild` 除租户 `ADMIN` JWT 外须携带匹配的 `X-Admin-Token` 头（留空时 fail-closed 返回 403） |
| `LINKFORGE_CACHE_BUS_ENABLED` | `true` | Redis pub/sub 多实例 Bloom `put` 与 L1 失效广播总线开关 |
| `LINKFORGE_L1_ENABLED` / `_MAXIMUM_SIZE` / `_TTL_SECONDS` | `true` / `10000` / `10` | 本进程 Caffeine L1 开关与容量；`RoutingSnapshotCache`（不可变版本快照 L1，10m 空闲过期）同步复用 `ENABLED` 与 `MAXIMUM_SIZE` |
| `LINKFORGE_SINGLEFLIGHT_ENABLED` / `_WAIT_TIMEOUT_MS` | `true` / `500` | 同进程 `(code, linkVersion)` 冷快照合并回源开关与等待超时 |
| `LINKFORGE_CACHE_TTL_JITTER_SECONDS` | `300` | Redis L2 缓存 TTL 随机向上抖动秒数（防雪崩） |
| `LINKFORGE_ABSENT_TTL_SECONDS` / `_JITTER_SECONDS` | `60` / `30` | Redis 空值缓存 TTL 与抖动（`<=0` 关闭空值缓存） |

---

## 5. 点击统计、Outbox、对账与门禁

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `LINKFORGE_TIMEZONE` | `Asia/Shanghai` | 统一业务时区（对应 `linkforge.timezone`），同时作用于 `ApiKeyAuthFilter` 自然日配额切分与 `ClickStatsService.versionReport()` 版本归因统计窗口 |
| `LINKFORGE_SYNC_CLICK_ENABLED` | `true` | 是否在跳转事务内同步写 `lf_click_log`（关闭后由消费端回填明细） |
| `LINKFORGE_ASYNC_CLICK_ENABLED` | `true` | 是否启用 Outbox + RabbitMQ 异步点击管道 |
| `LINKFORGE_MQ_RELAY_ENABLED` | `true` | Outbox Relay 定时投递开关 |
| `LINKFORGE_MQ_LISTENER_AUTO_STARTUP` / `_DEFAULT_REQUEUE_REJECTED` | `true` / `false` | RabbitMQ 消费者自启开关及消费异常是否重入队（默认 `false` 直落死信队列） |
| `LINKFORGE_MQ_RELAY_BATCH_SIZE` / `_FIXED_DELAY_MS` / `_INITIAL_DELAY_MS` / `_MAX_ATTEMPTS` | `100` / `2000` / `3000` / `30` | Relay 单批条数、轮询间隔、初始延迟与最大重试次数 |
| `LINKFORGE_MQ_RELAY_MAX_BATCHES_PER_TICK` / `_LEASE_SECONDS` | `20` / `60` | Relay 单轮有界多批排空最大批数与 `FOR UPDATE SKIP LOCKED` 租约时长（秒） |
| `LINKFORGE_MQ_RECONCILE_FIXED_DELAY_MS` | `30000` | `ClickLogReconciler` 对账安全网轮询间隔（仅 `sync` 开启时生效） |
| `LINKFORGE_MQ_RECONCILE_LOOKBACK_HOURS` | `168` | `ClickLogReconciler` 有界回看窗口小时数（默认 7 天，`<=0` 自动回退 168，配合 V22 索引防全表扫描） |
| `LINKFORGE_CLICK_FILTER_ENABLED` / `_PREFETCH_ENABLED` / `_BOT_UA_TOKENS` | `true` / `true` / 21 个具名 Bot | 非人点击（预取与预览 Bot）跳过计数配置；`_BOT_UA_TOKENS` 逗号分隔整表覆盖 |
| `LINKFORGE_PHISHING_ENABLED` / `_BLOCK_DOMAINS` / `_WARN_DOMAINS` / `_BLOCKLIST_FILE` / `_RELOAD_INTERVAL` | `true` / 空 / 空 / 空 / `30000` | 本地域名名单门禁开关、名单配置、外部名单文件路径与热加载间隔（ms） |
| `LINKFORGE_MALICIOUS_FEED_ENABLED` / `_URL` / `_INTERVAL_MS` / `_INITIAL_DELAY_MS` | `false` / URLhaus hostfile / `21600000` / `60000` | 可选恶意域名源定时同步（默认关闭，周期 6h） |
| `LINKFORGE_CLICKS_EXPORT_MAX_ROWS` | `100000` | 原始点击 CSV 单次导出最大行数 |
| `LINKFORGE_IDEMPOTENCY_TTL_SECONDS` | `86400` | 单条建链与 CSV 导入幂等结果保留秒数（默认 24h） |
| `LINKFORGE_IDEMPOTENCY_PEPPER` | `linkforge-dev-idempotency-pepper` | 建链幂等指纹内密码 HMAC 的 Pepper（**生产必须覆盖**；轮换会使窗口内旧幂等指纹触发 409） |

---

## 6. 密码短链、API Key、Webhook、物料与可观测性

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `LINKFORGE_LINK_ACCESS_TTL_SECONDS` | `3600` | 密码短链解锁 Cookie 有效期（秒） |
| `LINKFORGE_LINK_ACCESS_UNLOCK_IP_MAX` / `_CODE_MAX` / `_WINDOW_SECONDS` | `5` / `50` / `300` | 密码解锁两级前置限流（同 IP 同码 / 同码总量 / 窗口秒） |
| `LINKFORGE_APIKEY_QUOTA_PER_MINUTE` / `_PER_DAY` / `_MAX_ACTIVE` | `120` / `10000` / `10` | API Key 默认分钟滑窗、自然日配额（按 `LINKFORGE_TIMEZONE` 零点重置）与单用户最大活跃数（自定义上限由 `_MAX_QUOTA_PER_MINUTE=1000` / `_MAX_QUOTA_PER_DAY=100000` 约束） |
| `LINKFORGE_WEBHOOK_ENABLED` / `_SECRET_KEY` | `true` / 空 | Webhook 开关与 AES-256-GCM 静态加密主密钥（32 字节 Base64） |
| `LINKFORGE_WEBHOOK_RELAY_ENABLED` / `_FIXED_DELAY_MS` / `_BATCH_SIZE` / `_MAX_ATTEMPTS` / `_ALLOW_PRIVATE_TARGETS` | `true` / `2000` / `50` / `8` / `false` | Webhook Relay 开关、投递间隔、单批数、最大重试次数与私网目标测试开关（生产必须 `false`） |
| `LINKFORGE_WEBHOOK_RELAY_CONCURRENCY` / `_LEASE_SECONDS` | `8` / `60` | Webhook Relay 有界并发投递线程数（1..32）与 `FOR UPDATE SKIP LOCKED` 租约时长（秒） |
| `LINKFORGE_WEBHOOK_BACKOFF_BASE_SECONDS` / `_BACKOFF_MAX_SECONDS` / `_CONNECT_TIMEOUT_MS` / `_REQUEST_TIMEOUT_MS` | `10` / `3600` / `2000` / `5000` | Webhook 指数退避基数/上限（秒）与出站连接/请求超时（ms） |
| `LINKFORGE_WEBHOOK_AGGREGATE_MAX_PARTS` / `_SWEEP_FIXED_DELAY_MS` / `_SWEEP_INITIAL_DELAY_MS` | `10` / `5000` / `3000` | 聚合摘要单窗最大续篇数与封窗扫表节奏 |
| `LINKFORGE_PUBLIC_BASE_URL` | `http://localhost:8080` | QR 二维码码面与短时分享链的对外访问 Origin |
| `LINKFORGE_QR_SHARE_SECRET` | 空 | QR 短时分享签名密钥（留空时由 `JWT_SECRET` 域分离派生） |
| `LINKFORGE_METRICS_SCRAPE_TOKEN` | 空 | `/actuator/prometheus` Bearer 抓取令牌（留空时 fail-closed 返回 401） |
| `LINKFORGE_METRICS_BACKLOG_INTERVAL` | `15000` | Outbox / Webhook 积压后台采样间隔（ms） |
| `LINKFORGE_SENT_RETENTION_DAYS` | `7` | `SENT` 状态 Outbox 与 Webhook 投递行保留天数（`<=0` 关闭清理）；可选微调 `_CLEANUP_INTERVAL_MS`（`3600000`）、`_INITIAL_DELAY_MS`（`60000`）、`_BATCH_SIZE`（`1000`）、`_MAX_PASSES`（`10`） |
| `LINKFORGE_SCHEDULING_POOL_SIZE` | `6` | Spring 定时任务调度线程池大小（隔离 Outbox Relay 与 Webhook Relay） |

---

## 7. 基础连接与运行 Profile

- **服务与连接变量**：`SERVER_PORT`（默认 `8080`）、`SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATA_REDIS_HOST` / `PORT` / `PASSWORD`、`SPRING_RABBITMQ_HOST` / `PORT` / `USERNAME`、`GRAFANA_ADMIN_PASSWORD`。
- **生产收紧**：设置 `SPRING_PROFILES_ACTIVE=prod` 自动关闭 Swagger UI 与内置单文件控制台，并将 `/actuator/health` 详情收紧为 `when_authorized`（详见 [运维与故障演练指南](../guides/operations-and-drills.md#生产配置收紧prod-profile)）。
