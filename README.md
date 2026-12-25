<h1 align="center">LinkForge</h1>

<p align="center">
  <b>生产级多租户短链投放、不可变版本化路由与可对账点击分析引擎</b><br/>
  Java 17 · Spring Boot 3.3 · MySQL 8 · Redis 7 · RabbitMQ 4.4 · Prometheus & Grafana
</p>

<p align="center">
  <a href="https://github.com/NorthAdb/LinkForge/releases"><img src="https://img.shields.io/github/v/release/NorthAdb/LinkForge?style=flat-square&label=Release&color=2563eb" alt="Release"></a>
  <a href="https://github.com/NorthAdb/LinkForge/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/NorthAdb/LinkForge/ci.yml?branch=main&style=flat-square&label=CI" alt="CI"></a>
  <img src="https://img.shields.io/badge/Java-17-ea580c?style=flat-square" alt="Java 17">
  <img src="https://img.shields.io/badge/Spring_Boot-3.3.5-16a34a?style=flat-square" alt="Spring Boot 3.3.5">
  <img src="https://img.shields.io/badge/Flyway-V1--V23-dc2626?style=flat-square" alt="Flyway V1-V23">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-0284c7?style=flat-square" alt="License: MIT"></a>
</p>

<p align="center">
  <a href="#-为什么是-linkforge">核心亮点</a> ·
  <a href="#-系统架构">系统架构</a> ·
  <a href="#-实测基准与监控实盘">压测与监控</a> ·
  <a href="#-60-秒快速启动">快速启动</a> ·
  <a href="#-文档导航">文档中心</a>
</p>

<br/>

<table align="center">
  <tr>
    <td align="center"><b>0 次 / 500 req</b><br/><sub>热路径路由快照查库<br/>（优化前 217–254 次）</sub></td>
    <td align="center"><b>600+ 自动化测试</b><br/><sub>53 单测 · 88 Testcontainers IT<br/>+ Playwright 真实浏览器回归</sub></td>
    <td align="center"><b>4 项 CI 混沌与恢复演练</b><br/><sub>双 Relay 竞态 · 独立对账<br/>MQ 跨版迁移 · 控制台回归</sub></td>
    <td align="center"><b>主链路 Fail-Open</b><br/><sub>Redis 停服 / MySQL 只读 /<br/>Webhook 5xx 均不阻断 302</sub></td>
  </tr>
</table>

> **LinkForge** 不是一个“Redis + MySQL 存映射”的玩具短链 Demo，而是一套面向真实投放与多租户运维场景设计的后端工程系统：覆盖 **规则草稿预览 → 乐观锁版本发布与回滚 → 低延迟 302 跳转 → 事务性 Outbox 异步统计与 SSRF 钉死 Webhook 推送** 的完整闭环，并以可复现的同机压测与自动化故障演练验证每条工程承诺。

---

## 🎯 为什么是 LinkForge

相比传统只做“生成短码 + 查 Redis 302”的示例项目，LinkForge 重点解决 4 类真实生产难题：

| 工程难题 | LinkForge 的解法 | 深入阅读 |
| :--- | :--- | :--- |
| **1. 缓存一致性 vs 热路径延迟** | Bloom 双缓冲原子重建 + Redis 空值缓存前置挡死无效穿透；对主记录保留主键级权威状态读（停用/过期/改密毫秒生效），同时将**不可变 `(linkId, linkVersion)` 路由快照**缓存在有界 Caffeine L1 + `SingleFlight`，热路径快照查库归零且免跨实例失效广播。 | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **2. 并发改规则踩踏与归因失真** | 任意规则发布/启停/回滚均生成不可变版本快照并通过 `expectedVersion` 乐观锁拦截并发覆写（返回 `409`）；支持草稿零副作用预览、非破坏性回滚，以及绑定跳转当下生效版本的精准点击归因与带适用性门控的 A/B 卡方诊断。 | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **3. 异步统计丢数、重复与积压** | 点击明细与 `lf_outbox` 同 MySQL 事务提交；Outbox 与 Webhook Relay 均基于 **`FOR UPDATE SKIP LOCKED` 短事务租约**实现多实例互斥认领、有界多批排空与并发投递；Publisher Confirm + Mandatory Return + 消费端 `eventId` 唯一键保证至少一次投递下的精确单次聚合，辅以 7 天有界索引对账安全网与独立脚本核验。 | [点击统计与 Outbox](docs/architecture/click-outbox-pipeline.md) |
| **4. 多租户越权、限流绕过与 SSRF** | Access(1h) + Refresh(30d) 单次原子轮换与泄露撤族；登录行锁复核 `token_version`/`password_hash` 关闭 TOCTOU 窗口；Redis Lua 滑动/固定窗口（Redis `TIME` 消漂移）；右侧可信 XFF 解析；Apache HttpClient 5 自定义 `DnsResolver` + 6 类 IPv6 保留段拦截彻底封堵 Webhook DNS Rebinding SSRF。 | [安全与认证设计](docs/architecture/security-and-auth.md) |

---

## 🧱 系统架构

```mermaid
flowchart LR
    C["Client / 管理控制台"]
    subgraph APP["Spring Boot 3.3 · Java 17"]
        API["管理 API · 版本发布 · 回滚 · 预览"]
        R["跳转 /r/{code}\n限流 → Bloom/空值 → 主库状态 → 快照 L1/SF"]
        ST["统计 · 版本归因 · 流式 CSV 导出"]
        PROM["/actuator/prometheus\nBearer 令牌守卫"]
    end
    RD[("Redis 7\nLua 限流 · 空值缓存\nL2 缓存 · pub/sub 广播")]
    MY[("MySQL 8 (Flyway V1–V23)\n短链 · 不可变版本 · 事务幂等\n点击明细 · 维度汇总 · Outbox")]
    MQ{{"RabbitMQ 4.4.1\nclick.exchange / DLQ"}}
    RELAY["Outbox Relay\nSKIP LOCKED 租约 · Confirm/Return"]
    CONS["Click Consumer\neventId 幂等聚合"]
    WH["Webhook Relay\n并发投递 · DNS Pinning SSRF"]
    OBS["Prometheus & Grafana\nSLO / 最老积压告警"]

    C --> API --> MY
    API -.->|"Bloom put / L1 失效"| RD
    C --> R
    R -->|"1. 限流 · 2-3. 空值探针"| RD
    R -->|"4. 状态读 · 5. 冷快照 & 同事务写"| MY
    MY --> RELAY --> MQ --> CONS --> MY
    MY --> WH
    C --> ST --> MY
    OBS --> PROM
```

**核心数据流一览**
- **跳转热路径（5 步）**：① Redis Lua 滑窗限流（可信 IP，故障 fail-open） → ② 进程内 Bloom 过滤器 + Redis 空值缓存前置拦截无效码 → ③ `uk_code` 读权威状态（停用/过期/密码/版本号即时生效） → ④ 域名 BLOCK/密码锁/WARN 门禁 + 不可变 `(linkId, linkVersion)` Caffeine L1 / `SingleFlight` 加载 → ⑤ 条件规则收窄抽签，合格 `GET` 同事务落盘点击与 Outbox（写库异常 fail-open 照常 302）。
- **异步管道（3 步）**：① 同事务写 `lf_outbox(PENDING)`（热路径零 MQ I/O） → ② `ClickOutboxRelay` 短事务租约认领 + 有界多批排空 + Confirm/Return 双确认 → ③ `ClickEventConsumer` 凭 `lf_consumed_event` 唯一索引幂等聚合并触发 Webhook / 有界窗口对账兜底。

---

## 📊 实测基准与监控实盘

### 同机 Linux 跳转基准对照（`v3.1.0` vs 版本化前基线）

同一 Ubuntu 24.04 runner（应用限 **2 CPU / 1 GiB**，并发 10，交替 3 轮共 9,000 请求，逐请求校验 `302 + Location`，**错误率 0%**；详见 [性能压测报告](docs/benchmarks/redirect-benchmark.md)）：

| 压测场景 | 基线吞吐 (`03939fa`) | 当前吞吐 (`v3.1.0`) | P95 延迟变化 | 快照表 `lf_link_version` 查库 / 500 req |
| :--- | ---: | ---: | ---: | ---: |
| **热 HEAD（纯读路径）** | 280.17 req/s | **293.20 req/s** (`+4.6%`) | 65.07 → **64.47 ms** | 217 → **0** |
| **默认 GET（同步明细 + Outbox）** | 219.64 req/s | **231.34 req/s** (`+5.3%`) | 74.00 → **72.59 ms** | 254 → **0** |
| **仅 Outbox GET（纯异步写）** | 247.19 req/s | **255.73 req/s** (`+3.5%`) | 70.22 → **67.63 ms** | 233 → **0** |

### 自动 Provision 的 Grafana SLO 看板

<table>
  <tr>
    <td><img src="docs/img/grafana-redirect-slo.png" alt="Redirect SLO Dashboard" /></td>
    <td><img src="docs/img/grafana-singleflight-outbox.png" alt="Cache SingleFlight and Outbox Dashboard" /></td>
  </tr>
  <tr>
    <td align="center"><sub>跳转 QPS · P50/P95/P99 延迟 · SLO 达标率 · 限流与 Bot 过滤</sub></td>
    <td align="center"><sub>L1/L2/Bloom 命中 · SingleFlight · Outbox & Webhook 积压</sub></td>
  </tr>
</table>

<details>
<summary>查看第 3 张看板：API Key 配额、安全门禁与 JVM / HikariCP 监控</summary>
<p align="center">
  <img src="docs/img/grafana-keys-gates-jvm.png" alt="API Key Gates and JVM Dashboard" width="760" />
</p>
</details>

---

## 🚀 60 秒快速启动

**前置要求**：Docker Desktop（运行 MySQL 8 / Redis 7 / RabbitMQ 4.4.1）、JDK 17+、Maven 3.9+（无本地 Maven 可用 Docker 构建，见[本地运行指南](docs/guides/local-setup.md)）。

```bash
# 1. 准备环境变量并启动基础设施（等待 mysql / redis / rabbitmq 全部 healthy）
cp .env.example .env && docker compose up -d && docker compose ps

# 2. 编译打包并启动应用（默认监听 http://localhost:8080）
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

- **内置控制台**：`http://localhost:8080/` · **Swagger UI**：`http://localhost:8080/swagger-ui/index.html`（`prod` profile 自动关闭）
- **一键启用监控栈**：`docker compose --profile observability up -d`（Grafana `:3001` / Prometheus `:9090`，详见[可观测性指南](docs/guides/observability.md)）

---

## 🧩 完整能力矩阵与工程边界

<details>
<summary>展开查看全部 7 大模块能力清单（多租户 RBAC · 动态 A/B · 批量导入导出 · API Key · Webhook · CI 演练）</summary>

| 领域 | 核心实现要点 | 文档 |
| :--- | :--- | :--- |
| **多租户与鉴权** | Access(1h) + Refresh(30d) 原子轮换与重用撤族；`token_version` 即时吊销；登录行锁复核 `token_version`/`password_hash` 关闭 TOCTOU；敏感接口严格 JWT-only；租户邀请、ADMIN/MEMBER RBAC 与行锁防并发降级最后管理员 | [安全与认证设计](docs/architecture/security-and-auth.md) |
| **短链与版本发布** | 区分大小写短码（`utf8mb4_0900_bin`）、MySQL 同事务建链幂等（含密码 HMAC 指纹）、租户复合索引检索、RFC4180 批量 CSV 导入（≤100 行部分成功 + 文件行号回溯）；规则草稿预览、乐观锁版本发布与安全回滚 | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **动态路由与 A/B** | 单链 ≤10 变体权重分流，支持设备/OS/语言/跨午夜时间窗（按开窗日归属星期）收窄候选；卡方拟合优度诊断与适用性门控（防条件路由或配置变更输出失真结论） | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) |
| **高可靠点击管道** | Transactional Outbox 同事务落库 + `FOR UPDATE SKIP LOCKED` 租约与有界多批排空 + Confirm/Return 投递 + `eventId` 幂等聚合 + 死信队列 + 7 天有界索引对账；`StreamingResponseBody` 千行游标流式导出 10 万行 CSV | [点击统计与 Outbox](docs/architecture/click-outbox-pipeline.md) |
| **限流与安全门禁** | 全入口 Redis ZSET + Lua 滑窗（Redis `TIME` + `Retry-After`）与 API Key 原子 Lua 日配额；右侧可信 XFF 校验；BCrypt 密码短链（先两级限流后验密）；`O(labels)` 本地域名门禁 + 可选 URLhaus 定时同步；非人预取/Bot 过滤 | [安全与认证设计](docs/architecture/security-and-auth.md) |
| **开放集成与物料** | USER/TENANT 双 Scope API Key（SHA-256 存储 + 统一时区双窗配额）；HMAC + AES-256-GCM Webhook（租约并发池 + 聚合摘要 + 自定义 `DnsResolver` & 6 类 IPv6 保留段封堵 SSRF）；ZXing 二维码与短时签名分享 | [REST API 参考](docs/reference/api-reference.md) |
| **可观测与运维** | 令牌守卫 `/actuator/prometheus`、全 Controller HTTP URI 低基数白名单、平台 `X-Admin-Token` 运维门禁、自动 Provision Grafana SLO 看板、Outbox/Webhook 最老积压告警、`X-Correlation-Id` 日志关联与 `prod` 安全收紧 | [可观测性指南](docs/guides/observability.md) |

</details>

**明确的设计取舍与非目标（Non-Goals）**
- **强实时状态 vs 纯缓存跳转**：在 Bloom 与空值缓存挡掉无效流量后，保留对 `lf_short_link` 的主键级轻量状态读，以换取停用、过期、改密与切版的强实时生效；不可变路由快照则完全由 Caffeine L1 承接。
- **单体多实例演进优先**：当前聚焦多实例无状态水平扩展、Outbox 租约并发与显式 fail-open，**明确不做**独立前端 SPA、GeoIP 地域分流、Spring Cloud/Seata 微服务拆分及公网出口代理（完整登记见 [路线图与待办](docs/roadmap/backlog.md)）。

---

## 📚 文档导航

| 分类 | 文档入口 |
| :--- | :--- |
| **文档中心** | [产品文档总览](docs/README.md) |
| **架构设计** | [路由与版本一致性](docs/architecture/redirect-and-versioning.md) · [点击统计与 Outbox](docs/architecture/click-outbox-pipeline.md) · [安全与认证设计](docs/architecture/security-and-auth.md) |
| **运行与运维** | [本地运行与排错](docs/guides/local-setup.md) · [运维、迁移与故障演练](docs/guides/operations-and-drills.md) · [可观测性与 SLO](docs/guides/observability.md) |
| **技术参考** | [REST API 参考](docs/reference/api-reference.md) · [配置参考](docs/reference/configuration.md) · [指标参考](docs/reference/metrics.md) · [变更日志](docs/reference/changelog.md) |
| **压测与规划** | [性能压测与同机对照](docs/benchmarks/redirect-benchmark.md) · [路线图与待办](docs/roadmap/backlog.md) |
| **备考归档** | [学习笔记、源码精读与面试资料 (`docs/study/`)](docs/study/README.md) |

---

## 📄 License

本项目基于 [MIT License](LICENSE) 开源。
