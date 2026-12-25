<h1 align="center">LinkForge</h1>

<p align="center">
  <b>多租户短链投放、版本化路由与高可靠点击分析引擎</b><br/>
  基于 Spring Boot 3 · Java 17 · MySQL 8 · Redis 7 · RabbitMQ 4.4 构建
</p>

<p align="center">
  <a href="https://github.com/NorthAdb/LinkForge/releases"><img src="https://img.shields.io/github/v/release/NorthAdb/LinkForge?style=flat-square&label=Release" alt="Release"></a>
  <a href="https://github.com/NorthAdb/LinkForge/actions/workflows/ci.yml"><img src="https://github.com/NorthAdb/LinkForge/actions/workflows/ci.yml/badge.svg?branch=main" alt="CI"></a>
  <img src="https://img.shields.io/badge/Java-17-orange?style=flat-square" alt="Java 17">
  <img src="https://img.shields.io/badge/Spring_Boot-3.3.5-6DB33F?style=flat-square" alt="Spring Boot 3.3.5">
  <img src="https://img.shields.io/badge/Flyway-V1--V23-CC0200?style=flat-square" alt="Flyway V1-V23">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="License: MIT"></a>
</p>

<p align="center">
  <a href="#-系统架构与核心链路">系统架构</a> ·
  <a href="#-60-秒快速启动">快速启动</a> ·
  <a href="#-工程质量与可观测性">压测与验证</a> ·
  <a href="#-文档导航">文档中心</a>
</p>

> **LinkForge** 提供从**规则草稿预览 → 乐观锁版本发布与回滚 → 低延迟 302 跳转 → 事务性 Outbox 异步统计与 Webhook 推送**的完整闭环。主链路坚持 **fail-open** 设计（Redis 故障、点击写库异常或 Webhook 5xx 均不阻断 302 跳转），配备 530+ 自动化测试、Playwright 浏览器回归、混沌故障演练与 Prometheus/Grafana SLO 监控栈。

---

## ✨ 核心能力

| 领域 | 核心机制与工程亮点 | 详细文档 |
|------|--------------------|----------|
| **多租户与鉴权** | Access(1h) + Refresh(30d) 单次原子轮换与重用撤族；`token_version` 即时吊销与登录锁内 `token_version`/`password_hash` 复核防并发窗口；敏感接口严格 JWT-only；租户邀请、ADMIN/MEMBER RBAC 与行锁防并发降级最后管理员 | [安全与认证设计](docs/architecture/security-and-auth.md) |
| **短链与版本发布** | 区分大小写短码、MySQL 同事务建链幂等（含密码指纹防复用）、租户索引分页与标签检索、RFC4180 批量 CSV 导入（部分成功 + 行号回溯）；规则草稿预览、版本发布与安全回滚 | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **动态路由与 A/B** | 单码多目标（≤10）权重分流，支持按设备/OS/语言/跨午夜时间窗收窄候选；卡方拟合诊断与适用性门控（防条件路由或配置变更失真） | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **高可靠点击管道** | Transactional Outbox 同事务落库 + `FOR UPDATE SKIP LOCKED` 租约认领与有界多批排空 + RabbitMQ Confirm/Return 投递 + 消费端 `eventId` 幂等去重 + 死信隔离 + 有界索引对账；支持流式 10 万行 CSV 导出与覆盖索引统计 | [点击统计与 Outbox](docs/architecture/click-outbox-pipeline.md) |
| **限流与安全门禁** | Redis ZSET + Lua 滑动窗口日志（Redis `TIME` 消除时钟漂移 + `Retry-After`）；右侧可信 XFF 解析与限长；BCrypt 密码短链（先限流后校验）；`O(labels)` 本地域名门禁 + 可选 URLhaus feed；非人预取/Bot 过滤 | [安全与认证设计](docs/architecture/security-and-auth.md) |
| **开放集成与物料** | USER/TENANT 双 Scope API Key（SHA-256 存储 + 双窗配额）；HMAC + AES-256-GCM 加密 Webhook（`SKIP LOCKED` 租约 + 有界并发池 + 聚合摘要 + 自定义 `DnsResolver` 与 IPv6 保留段封堵 SSRF）；ZXing 二维码与短时签名分享 | [API 参考](docs/reference/api-reference.md) |
| **可观测与运维** | 令牌守卫 `/actuator/prometheus`、平台 `X-Admin-Token` 运维门禁、自动 Provision Grafana SLO 看板、Outbox/Webhook 最老积压告警、`X-Correlation-Id` 全链路日志关联、Flyway V1–V23 与 `prod` 安全收紧 | [可观测性指南](docs/guides/observability.md) |

---

## 🧱 系统架构与核心链路

```mermaid
flowchart LR
    C["Client / 控制台"]
    subgraph APP["Spring Boot 3 · JWT / API Key"]
        API["管理 API · 版本发布 · 回滚 · 预览"]
        R["跳转 /r/{code} · Bloom/空值前置\n主库状态 + 不可变快照 L1/SingleFlight"]
        ST["统计 · 版本归因 · 明细 · CSV"]
        PROM["/actuator/prometheus\n令牌守卫"]
    end
    RD[("Redis 7\n滑动窗口限流 · 空值缓存\nL2 缓存 · pub/sub 同步")]
    MY[("MySQL 8\n短链 · 版本快照 · 建链幂等\n点击明细 · 维度汇总 · Outbox")]
    MQ{{"RabbitMQ 4.4.1\nclick.exchange / DLQ"}}
    RELAY["Outbox Relay\nConfirm + Return"]
    CONS["Consumer\neventId 幂等聚合"]
    WH["Webhook Relay\nSSRF 钉死 + HMAC"]
    OBS["Prometheus & Grafana\nSLO / 最老积压告警"]

    C --> API --> MY
    API -->|"Bloom put / L1 失效"| RD
    C --> R
    R -->|"1. 限流 · 2-3. 空值探针"| RD
    R -->|"4. 状态/版本 · 5. 冷快照 + 同事务写入"| MY
    MY --> RELAY --> MQ --> CONS --> MY
    MY --> WH
    C --> ST --> MY
    OBS --> PROM
```

**跳转热路径（5 步防穿透与一致性）**
1. **滑动窗口限流**：按可信客户端 IP 执行 Redis Lua 滑窗限流，超限返回 `429 + Retry-After`（Redis 故障显式 fail-open）。
2. **Bloom 与空值缓存前置短路**：进程内 Guava `CodeBloomFilter`（支持双缓冲无窗口原子重建 + Redis pub/sub 跨实例广播）及 Redis 空值缓存前置至数据库之前，无效短码零 DB 穿透直接 `404`；热码命中本进程 `UrlLocalCache` L1 可跳过空值探针。
3. **MySQL 主库权威状态读取**：按唯一索引 `uk_code` 读取实时 `status`、`expire_at`、`access_password_hash`、`link_version` 与 `original_url`，确保停用、过期、改密与版本切换即刻生效。
4. **安全门禁与不可变快照 L1**：依次执行域名 BLOCK(403) → 密码锁(HMAC Cookie，畸形 Base64 安全拒绝) → WARN(200)；多变体规则读取有界 Caffeine `RoutingSnapshotCache` L1 缓存（以不可变 `(linkId, linkVersion)` 为键，零跨实例失效成本），冷未命中由 `SingleFlight` 合并回源。
5. **动态抽签与 Fail-Open 记账**：按设备/OS/语言/跨午夜时间窗收窄候选并按权重抽签；`HEAD`/预取/具名预览 Bot 跳过计数，合格 `GET` 在同一事务写入点击明细与 Outbox（记录实际生效版本与变体），写库异常时事务回滚并递增 `linkforge.click.record.failopen`，主链路照常 `302`。

**异步点击管道（3 步最终一致）**
1. **同事务 Outbox**：点击明细与 `lf_outbox(PENDING)` 同事务提交，热路径零 MQ I/O。
2. **租约认领与 Confirm + Return 可靠投递**：`ClickOutboxRelay` 通过 `FOR UPDATE SKIP LOCKED` 短事务认领租约并在单轮内有界多批排空，仅在收到 Broker ACK 且未触发路由退回时标记 `SENT`，失败指数退避重试；过期 `SENT` 行定时清理。
3. **幂等聚合与有界对账**：`ClickEventConsumer` 依托 `lf_consumed_event` 唯一索引实现至少一次投递下的单次聚合、多维预聚合与 Webhook 入队；`ClickLogReconciler` 结合 Flyway V22 复合索引与默认 7 天回看窗口提供安全网兜底。

---

## 📊 工程质量与可观测性

| 验证维度 | 实测覆盖与交付证据 | 详细报告 |
|----------|--------------------|----------|
| **自动化测试** | 530+ 单元与 Testcontainers（MySQL/Redis/RabbitMQ）集成测试 + Node 契约 + Playwright Chromium 真实浏览器回归（CI 全量门禁） | [运维与 CI 指南](docs/guides/operations-and-drills.md) |
| **同机 Linux 基准** | 2 CPU / 1 GiB 限额、并发 10 交替三轮实测（1500/1500 零错，`d30aea1`）：热 HEAD `293.2 req/s`（P95 `64.5ms`）、默认 GET `231.3 req/s`（P95 `72.6ms`）、仅 Outbox GET `255.7 req/s`（P95 `67.6ms`）；不可变快照 L1 使热路径 `lf_link_version` 查库降至 `0/500` | [性能压测报告](docs/benchmarks/redirect-benchmark.md) |
| **故障与恢复演练** | `fault-drill.sh`（Redis 停服 / Webhook 5xx / MySQL 只读）、`outbox-drill.sh`、双 Relay 恢复、独立事件对账 `reconcile-clicks.mjs` 与 RabbitMQ `3.13.7 → 4.2.9 → 4.4.1` 升级冷恢复 | [运维与演练指南](docs/guides/operations-and-drills.md) |
| **可观测性栈** | 令牌守卫 `/actuator/prometheus`、自动 Provision Grafana SLO 看板、Outbox 最老积压与采样停滞双告警、`X-Correlation-Id` 全链路关联 | [可观测性指南](docs/guides/observability.md) |

<table>
  <tr>
    <td><img src="docs/img/grafana-redirect-slo.png" alt="LinkForge Redirect SLO Dashboard" /></td>
    <td><img src="docs/img/grafana-singleflight-outbox.png" alt="LinkForge SingleFlight & Outbox Dashboard" /></td>
  </tr>
  <tr>
    <td align="center"><sub>跳转 QPS / P50-P99 延迟 / SLO 达标率 / 限流与跳过</sub></td>
    <td align="center"><sub>L1/L2 命中 / Bloom / SingleFlight / Outbox 与 Webhook 积压</sub></td>
  </tr>
</table>

---

## 🚀 60 秒快速启动

**前置依赖**：Docker Desktop（容器化运行 MySQL 8 / Redis 7 / RabbitMQ 4.4.1）、JDK 17+、Maven 3.9+（无本地 Maven 可用 Docker 编译，见[详细指南](docs/guides/local-setup.md)）。

```bash
# 1. 准备环境变量并启动基础设施（等待 mysql / redis / rabbitmq 全部 healthy）
cp .env.example .env && docker compose up -d && docker compose ps

# 2. 编译并启动服务（默认监听 http://localhost:8080）
mvn -q -DskipTests package
set -a && source .env && set +a && java -jar target/linkforge-3.1.0.jar

# 3. 另开终端执行端到端冒烟（健康检查 → 登录 → 建链 → 302 跳转 → 禁用 404）
bash scripts/smoke.sh
```

<details>
<summary>Windows PowerShell 启动命令</summary>

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
mvn -q "-DskipTests" package
Get-Content .env | Where-Object { $_ -match '=' -and $_ -notmatch '^\s*#' } | ForEach-Object {
  $k, $v = $_.Split('=', 2); Set-Item "Env:$($k.Trim())" $v
}
java -jar target/linkforge-3.1.0.jar
```

</details>

- **Web 控制台**：`http://localhost:8080/` · **OpenAPI 文档**：`http://localhost:8080/swagger-ui/index.html`（`prod` profile 自动关闭）
- **监控栈**（可选）：`docker compose --profile observability up -d`（Grafana `:3001` / Prometheus `:9090`，配置见[可观测性指南](docs/guides/observability.md)）
- 完整多平台步骤、故障演练与排错手册见 [本地运行与排错指南](docs/guides/local-setup.md)。

---

## ⚖️ 设计取舍与边界

- **实时状态一致性 vs 纯缓存跳转**：在 Bloom 与空值缓存挡住无效流量后，仍对 `lf_short_link` 做一次主键级轻量状态读取，以换取停用、过期、改密与版本切换的强实时生效；多变体路由快照因其不可变性直接由本地 Caffeine L1 + SingleFlight 承接，热路径零快照查库。
- **本地域名名单门禁 vs 外部信誉 API**：门禁与可选 URLhaus 定时同步均在本地内存快照完成判定，确保跳转热路径零外部网络依赖，而非实时第三方钓鱼扫描服务。
- **Redis Lua 滑动窗口日志 vs 令牌桶**：用 ZSET + Redis `TIME` 消除多实例时钟漂移并精确返回 `Retry-After`，代价是每键内存上界为窗口内放行数，适配分钟级入口。
- **Transactional Outbox vs 同步双写 DB/MQ**：同事务落库换取消息不丢与主链路隔离，接受秒级（Relay 轮询）异步统计最终一致；同步明细写与异步预聚合的口径分层显式记录。
- **明确非目标（Non-Goals）**：不做独立前端 SPA、Geo 地理位置分流、多机房/Spring Cloud 拆分及 Webhook 出口代理隔离；完整登记项见 [路线图与待办](docs/roadmap/backlog.md)。

---

## 📚 文档导航

| 分类 | 文档入口 |
|------|----------|
| **文档中心** | [文档总览](docs/README.md) |
| **架构设计** | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) · [点击统计与 Outbox](docs/architecture/click-outbox-pipeline.md) · [安全与认证设计](docs/architecture/security-and-auth.md) |
| **运行与运维** | [本地运行与排错](docs/guides/local-setup.md) · [运维、迁移与故障演练](docs/guides/operations-and-drills.md) · [可观测性与 SLO](docs/guides/observability.md) |
| **技术参考** | [REST API 参考](docs/reference/api-reference.md) · [配置参考](docs/reference/configuration.md) · [指标参考](docs/reference/metrics.md) · [变更日志](docs/reference/changelog.md) |
| **压测与规划** | [性能压测与同机对照](docs/benchmarks/redirect-benchmark.md) · [路线图与待办](docs/roadmap/backlog.md) |
| **学习与归档** | [个人学习笔记、源码精读与面试资料 (`docs/study/`)](docs/study/README.md) |

---

## 📄 License

本项目基于 [MIT License](LICENSE) 开源。
