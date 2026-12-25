# 可观测性与 SLO 监控指南

LinkForge 内置 Micrometer + Prometheus 指标暴露、基于最老待处理年龄的积压告警、自动 Provision 的 Grafana SLO 看板，以及贯穿请求日志的 `X-Correlation-Id` 链路关联。

---

## 快速启动监控栈

监控组件位于 `docker-compose.yml` 的 `observability` profile（默认 `docker compose up -d` 不会启动它们）。

### 1. 生成抓取令牌（Fail-Closed）

`/actuator/prometheus` 受独立 Bearer 令牌守卫（常量时间比较）；**未配置令牌时对所有请求返回 `401`**，API Key 访问返回 `403`。

先在 `.env` 中设置 `LINKFORGE_METRICS_SCRAPE_TOKEN=<随机强令牌>`，再将完全一致的内容写入 `ops/observability/scrape-token`（末尾不要换行，该文件已加入 `.gitignore`）：

```bash
# macOS / Linux / Git Bash
printf '%s' "$LINKFORGE_METRICS_SCRAPE_TOKEN" > ops/observability/scrape-token
chmod 644 ops/observability/scrape-token
```

```powershell
# Windows PowerShell
Set-Content -NoNewline -Path ops/observability/scrape-token -Value $env:LINKFORGE_METRICS_SCRAPE_TOKEN
```

### 2. 启动 Prometheus 与 Grafana

```bash
docker compose --profile observability up -d
```

- **Prometheus**：`http://127.0.0.1:9090`（固定镜像 `prom/prometheus:v2.55.1`，端口仅绑定 `127.0.0.1`）
- **Grafana**：`http://127.0.0.1:3001`（固定镜像 `grafana/grafana-oss:11.3.0`，宿主机映射 3001 以避免与常见 3000 端口冲突；管理员口令见 `.env` 的 `GRAFANA_ADMIN_PASSWORD`）

Grafana 启动时会自动 Provision Prometheus 数据源（uid: `linkforge-prom`）及 **「LinkForge SLO」** 看板，无需手动导入 JSON。集成测试 `DashboardMetricsIT` 会校验看板引用的每个指标均真实存在于 `/actuator/prometheus` 输出中。

---

## Grafana 看板一览

> 看板中的 SLO 阈值（如 ≤100ms 延迟达标率）为本地演示参考目标，不代表生产 SLA 承诺；进程内组件（如 L1 缓存、Guava Bloom）的指标反映单实例本进程视角。

### 1. 跳转延迟、吞吐与 SLO 达标率

覆盖 `/r/{code}` QPS 与状态码分布、P50/P95/P99 分位延迟（`http.server.requests` 直方图 + SLO 桶）、≤100ms SLO 达标率、5xx 错误率，以及非人点击跳过与限流拒绝统计。

![LinkForge Redirect SLO Dashboard](../img/grafana-redirect-slo.png)

### 2. 缓存、SingleFlight 与 Outbox 积压

覆盖本进程 L1 命中/未命中、Redis L2 命中率、Bloom 拦截与重建、空值缓存、SingleFlight 合并与超时、`fail-open` 降级事件，以及 Outbox / Webhook 待投递数量与最老积压年龄。

![LinkForge SingleFlight and Outbox Dashboard](../img/grafana-singleflight-outbox.png)

### 3. API Key、安全门禁与 JVM / Hikari

覆盖 API Key 鉴权与配额拒绝、恶意域名门禁拦截/放行、密码短链解锁成功率，以及 JVM 内存/GC 与 HikariCP 连接池活跃/等待状态。

![LinkForge Keys Gates and JVM Dashboard](../img/grafana-keys-gates-jvm.png)

---

## 积压告警规则与低基数约束

### 后台采样与告警规则

积压指标由 `BacklogGauges` 定时任务（默认每 15 秒，`LINKFORGE_METRICS_BACKLOG_INTERVAL`）异步查库并缓存结果，**不在 Prometheus scrape 线程直接查库**；采样失败时保留上一次完整快照与时间戳。

Prometheus 规则文件 [`ops/observability/backlog.rules.yml`](../../ops/observability/backlog.rules.yml) 区分了两类告警，避免“采样停滞”被误判为“无积压”：

| 告警名称 | 触发条件 | 排查建议 |
|----------|----------|----------|
| **`LinkForgeOutboxPendingTooOld`** | 最老待投递 Outbox 超过 120s、pending > 0 且采样新鲜（≤60s） | 检查 RabbitMQ 连接、交换机路由与 `lf_outbox` 重试次数 |
| **`LinkForgeBacklogSampleStalled`** | 超过 60s 无新的成功采样（持续 30s） | 排查数据库连接池及定时调度线程池是否阻塞 |

### 标签低基数保障

所有自定义指标严格禁止将 `code`、目标 URL、域名、客户端 IP、用户 ID 或 API Key ID 作为 tag；HTTP 请求指标的 `uri` 仅保留 Spring MVC 模板路径（如 `/r/{code}`），防止 Prometheus 时序爆炸。

---

## 全链路日志关联（`X-Correlation-Id`）

- 每个 HTTP 响应均附带服务端生成的 `X-Correlation-Id` 响应头（不采信客户端伪造值），服务端日志以 `[%X{cid}]` 输出同一关联 ID，方便按单次请求串联排障。
- 5xx 异常或携带原始 cause 的业务异常由全局异常处理器在服务端记录**恰好一次**完整堆栈；客户端响应仅返回脱敏后的稳定错误文案（如 `bloom rebuild failed`），不泄露底层 SQL 或连接细节。

---

## 常见问题与 Linux 权限说明

- **Linux 下 Prometheus Target 永久 `DOWN`（`permission denied`）**：
  `prom/prometheus` 容器内默认以 `nobody` 用户运行，必须对挂载的 `/etc/linkforge/scrape-token` 具备读权限。若宿主机文件权限为 `600`，请执行 `chmod 644 ops/observability/scrape-token`（Windows Docker Desktop 不校验 Unix 权限位）。
- **Linux 下 Prometheus 抓不到宿主机应用**：
  `docker-compose.yml` 已配置 `host.docker.internal:host-gateway`；若将应用也放入独立容器运行，请确保共享同一 Docker 网络或调整 `ops/observability/prometheus.yml` 目标地址。

> 完整指标名称与标签清单请查阅 [指标参考](../reference/metrics.md)。
