# LinkForge 性能压测与同机对照

## Linux 同机跳转对照

### 不可变快照 L1 优化后对照（`d30aea1` vs `03939fa`）

在将 Bloom / 空值缓存前置至数据库读取之前并引入不可变 `(linkId, linkVersion)` 路由快照本地 L1 缓存（`RoutingSnapshotCache`）后，提交 `03939fa`（版本化之前基线）与 `d30aea1`（优化后）在同一台 Ubuntu 24.04 GitHub runner 上交替执行对照验证。宿主使用 Intel Xeon Platinum 8573C、4 vCPU、约 15.6 GiB，Linux `7.0.0-1020-azure` x86_64。应用为 `eclipse-temurin:17-jre`，限 2 CPU / 1 GiB，堆 256–512 MiB；MySQL 8.0 使用 2 CPU / 2 GiB 与 tmpfs；Redis 7、RabbitMQ 与 Node `22.23.5` 负载器均在同一 Docker bridge。[原始日志与制品（CI Run #51734230747）](https://github.com/NorthAdb/LinkForge/actions/runs/51734230747)

每版每组跑 3 次，每次并发 10、预热 100、采样 500，100% 请求访问同一已存在普通短链，逐请求校验 HTTP 302 与完整 `Location`。下表为 3 轮中位数 [最小, 最大]，全部场景错误率为 **0%**（`9000/9000` 有效）：

| 请求 | 版本 | 有效样本 | P95（ms） | P99（ms） | 有效请求/s | Hikari 平均获取连接（ms） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 热 HEAD | 旧 (`03939fa`) | 1500/1500 | 65.07 [63.98, 65.55] | 75.67 [71.57, 77.37] | 280.17 [275.89, 282.16] | 0.065 [0.012, 0.066] |
| 热 HEAD | 当前 (`d30aea1`) | 1500/1500 | **64.47** [61.78, 68.35] | **72.75** [68.68, 81.29] | **293.20** [277.96, 297.51] | 0.016 [0.010, 0.089] |
| 默认 GET | 旧 (`03939fa`) | 1500/1500 | 74.00 [73.11, 74.58] | 80.91 [80.39, 82.91] | 219.64 [214.18, 226.49] | 0.018 [0.018, 0.020] |
| 默认 GET | 当前 (`d30aea1`) | 1500/1500 | **72.59** [72.07, 72.70] | **80.37** [80.34, 81.68] | **231.34** [230.44, 234.35] | 0.066 [0.016, 0.096] |
| 仅 Outbox GET | 旧 (`03939fa`) | 1500/1500 | 70.22 [66.63, 72.93] | 79.49 [78.54, 80.02] | 247.19 [238.89, 252.88] | 0.014 [0.013, 0.035] |
| 仅 Outbox GET | 当前 (`d30aea1`) | 1500/1500 | **67.63** [67.54, 68.29] | **75.13** [74.73, 77.00] | **255.73** [254.67, 267.88] | 0.033 [0.019, 0.048] |

常规组每约 100 ms 采样连接池，等待队列峰值均为 0；所有 GET 场景在消费追平后账本均严格核对 `600` 次点击（含 100 次预热），HEAD 为 `0`。以下为每 500 采样请求的 MySQL `SELECT` 计数中位数 [最小, 最大]：

| 请求 | 旧版 (`03939fa`) `lf_short_link` | 旧版 (`03939fa`) `lf_link_variant` | 当前 (`d30aea1`) `lf_short_link` | 当前 (`d30aea1`) `lf_link_version` |
| --- | ---: | ---: | ---: | ---: |
| 热 HEAD | 162 [153, 171] | 500 [500, 500] | 500 [500, 500] | **0 [0, 0]** |
| 默认 GET | 233 [230, 250] | 500 [500, 500] | 500 [500, 500] | **0 [0, 0]** |
| 仅 Outbox GET | 226 [201, 231] | 500 [499, 500] | 500 [500, 500] | **0 [0, 0]** |

**前后对照结论（`bf25a2b` → `d30aea1`）**：
- **快照回源 SQL 降幅 100%**：优化前（下方 `bf25a2b` 样本）每 500 请求仍需执行 `217–254` 次 `lf_link_version` 查询；引入不可变快照 L1 后，三组场景仅在预热阶段触发 `1` 次 SingleFlight 加载，500 次采样期 `lf_link_version` 查询全部降至 **`0 [0, 0]`**（总读 SQL 从 `03939fa` 的 `662–733` 次与 `bf25a2b` 的 `717–754` 次降至固定 `500` 次权威状态读）。
- **吞吐与延迟全面优于版本化前基线**：在保留每次请求强一致主记录校验（停用、过期、改密、切版即刻生效）的前提下，同机中位吞吐在热 HEAD（`+4.6%`）、默认 GET（`+5.3%`）与仅 Outbox GET（`+3.5%`）三组均高于 `03939fa`，P95/P99 同步下降。

**慢库回源放大实验（`#51734230747`）**：2 个 Java 实例、单客户端 32 并发 HEAD（每实例 16）、SingleFlight 等待超时 `500ms`。`d30aea1` 夹具显式设置 `l1_enabled=false` 以压测冷快照未命中路径。两版均 `32/32` 零错跳转，每实例 `1` 次 leader 读取 + `15` 次超时独立回源，SQL 阻塞峰值均为 `10 / 10`；Hikari 等待队列采样峰值旧版 `8 / 8`、当前 `8 / 7`，P99 分别为 `3634.71` ms 与 `3590.44` ms。

---

### 优化前历史同机对照（`bf25a2b` vs `03939fa`）

提交 `03939fa` 与 `bf25a2b`（引入 `RoutingSnapshotCache` L1 之前）在同一台 Ubuntu 24.04 GitHub runner 上交替执行。宿主使用 Intel Xeon 6975P-C、4 vCPU、约 15.3 GiB，Linux `7.0.0-1018-aws` x86_64。应用为 Temurin 17.0.21.1，限 2 CPU / 1 GiB，堆 256–512 MiB。MySQL 使用 2 CPU / 2 GiB 和 tmpfs。Redis、RabbitMQ 与 Node 负载均在同一 Docker bridge，资源与 [Linux 跳转基线](../study/source-learning/2027-spring-review/batch-1-evidence.md#linux-跳转基线) 相同。历史基线样本使用 AMD 宿主，此处重跑旧包以确保同机可比。[原始日志和镜像 ID](https://github.com/NorthAdb/LinkForge/actions/runs/46880120522/job/143460524700)

每版每组跑 3 次，每次并发 10、预热 100、采样 500，100% 请求访问同一已存在普通短链。每次同时检查 HTTP 302 与完整 Location。下表为中位数 [最小, 最大]，单位见表头。

| 请求 | 版本 | 有效样本 | P95（ms） | P99（ms） | 有效请求/s | Hikari 平均获取连接（ms） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 热 HEAD | 旧 | 1500/1500 | 59.16 [58.46, 60.05] | 67.30 [64.53, 67.45] | 326.49 [321.13, 332.65] | 0.012 [0.005, 0.021] |
| 热 HEAD | 当前 | 1500/1500 | 61.07 [57.19, 65.15] | 65.35 [64.29, 73.04] | 316.66 [314.81, 324.52] | 0.011 [0.009, 0.016] |
| 默认 GET | 旧 | 1500/1500 | 68.50 [67.88, 68.55] | 75.43 [73.84, 77.44] | 256.58 [250.82, 256.77] | 0.038 [0.033, 0.063] |
| 默认 GET | 当前 | 1500/1500 | 67.88 [67.57, 68.79] | 77.48 [74.84, 77.98] | 254.32 [252.90, 255.89] | 0.074 [0.022, 0.084] |
| 仅 Outbox GET | 旧 | 1500/1500 | 65.42 [64.23, 66.19] | 73.68 [70.61, 76.09] | 277.02 [275.16, 279.30] | 0.016 [0.013, 0.020] |
| 仅 Outbox GET | 当前 | 1500/1500 | 65.50 [63.68, 67.37] | 72.75 [72.06, 73.68] | 276.84 [273.72, 286.58] | 0.029 [0.017, 0.029] |

常规组每约 100 ms 采样一次连接池，等待队列峰值均为 0。平均连接获取耗时按测量窗口 Hikari timer 的 count/sum 差计算，涵盖同实例的后台任务。以下为每 500 请求的 SQL 摘要中位数 [最小, 最大]。按 SQL 表分别计数，独立核对结果以实际账本为准。

| 请求 | 旧版主记录 SELECT | 旧版变体 SELECT | 当前主记录 SELECT | 当前版本快照 SELECT |
| --- | ---: | ---: | ---: | ---: |
| 热 HEAD | 165 [149, 166] | 499 [499, 499] | 500 [499, 500] | 217 [205, 232] |
| 默认 GET | 215 [214, 223] | 499 [499, 500] | 500 [500, 500] | 254 [236, 260] |
| 仅 Outbox GET | 212 [208, 238] | 500 [498, 500] | 500 [500, 500] | 233 [232, 263] |

每次 GET 的追平账本单独核对了 600 条点击明细、600 条 Outbox、600 次报表点击（含预热），HEAD 为 0。仅 Outbox 模式由消费端回填明细。SQL 摘要偶有少计，脚本仍按实际行数检验。主记录查询增加，旧版逐请求查变体改为按版本合并快照查询。延迟区间在这个负载下有重叠，保留新请求的权威状态读取和版本快照。

慢库实验另测两个 Java 实例，从同一客户端并发发 32 个 HEAD，每个实例 16 个，SingleFlight 等待阈值为 500 ms。短时持有该版 SingleFlight 访问表的写锁，以阻塞对应读路径。旧版锁 `lf_short_link`，当前版锁 `lf_link_version`。这是两个实现的故障阶段对照，锁住的表不同。两版均 32/32 正确跳转，每实例 1 次 leader 读取、15 次超时独立回源，每实例 SQL 阻塞峰值 10。Hikari 等待队列采样峰值旧版为 7 / 8，当前为 8 / 7，P99 分别为 3412.60 / 3439.23 ms。锁由夹具控制，结果用于观察回源放大。

同机复跑时用同一脚本依次喂入两个已打包发行包，交替顺序并重复三次（旧基线 `03939fa` 需固定 `RABBIT_IMAGE=3.13.7` 以匹配当时客户端兼容范围；也可直接在 GitHub Actions 手动运行 `workflow_dispatch` 触发 `linux-redirect-comparison` 作业）：

```bash
export REQUESTS=500 WARMUP=100 CONCURRENCY=10 MEASURE_POOL=1
export RABBIT_IMAGE=rabbitmq:3.13.7-management-alpine@sha256:606d8c0d6b3c18d1da9afc53bc7cdb2a8d5486df91b5a9830e9e07626c9ae281
# 从 03939fa 与当前版本分别打包，将路径替换为对应的 jar。
run_old() {
  bash scripts/redirect-baseline.sh /abs/old.jar 03939fa dev
}
run_current() {
  bash scripts/redirect-baseline.sh /abs/current.jar current dev
}
run_old && run_current && run_current && run_old && run_old && run_current
SLOW_DB_TABLE=lf_short_link bash scripts/redirect-baseline.sh /abs/old.jar 03939fa slow
SLOW_DB_TABLE=lf_link_version bash scripts/redirect-baseline.sh /abs/current.jar current slow
```

---

## Windows 历史写路径分解（2026-10-24，仅供参考）

> 下文为早期版本（`df904f8`，Windows 10 + Docker Desktop/WSL2 命名卷，固定窗口限流）的写路径占比拆解实验，**仅用于说明“同步写 MySQL vs 仅异步路径”的数量级差异，不代表当前 Linux 容器性能**。

<details>
<summary>展开查看历史 Windows 压测环境、结果与原始输出</summary>

### 环境

| 项 | 值 |
|----|----|
| OS | Windows 10 (10.0.26300)，Git Bash (MINGW64) |
| CPU | Intel Core i5-8400 @ 2.80GHz（6 核） |
| 内存 | 24 GB |
| Docker | Docker Desktop client/server 29.9.2（WSL2 后端，依赖用命名卷） |
| 应用 | LinkForge jar，宿主 JDK 21 运行（Java 17 字节码），端口 8080，默认 dev profile |
| 依赖 | MySQL 8.0 / Redis 7 / RabbitMQ 3.13（docker compose，命名卷） |
| 压测工具 | **wrk 4.x**（镜像 `skandyla/wrk`，容器内运行） |
| 拓扑 | wrk(容器) → host.docker.internal:8080 → 应用(宿主) → 依赖(compose) |
| 限流 | 压测期间通过环境变量临时调高：`LINKFORGE_REDIRECT_RATE_MAX=1000000`、`LINKFORGE_CREATE_RATE_MAX=1000000`（不调高测到的是 429） |

命令（完整）：`bash scripts/bench.sh`（脚本自带：起应用（调高限流）→ 登录 → 建热点码预热 → 基线/场景/正式/创建五段 wrk → Redis 命中率 → 停应用）。

### 结果总表

| 场景 | 命令参数 | QPS | P50 | P99 | 错误 |
|------|----------|-----|-----|-----|------|
| GET /api/health（基线，无 DB 写） | t2 c10 10s | **888.8** | 9.9ms | 62.8ms | 0 |
| GET /r/{code} 场景 default（双写开） | t2 c10 15s | 13.3 | 678ms | 1.31s | 0 |
| GET /r/{code} 场景 no-mq（关异步发布） | t2 c10 15s | 11.6 | 678ms | 1.73s | 0（1 超时） |
| GET /r/{code} 场景 no-sync（关同步明细） | t2 c10 15s | **276.1** | **31.4ms** | 689ms | 0 |
| GET /r/{code} 正式（default） | t4 c50 30s | **14.9** | 1.72s | 2.00s | 364 超时（>2s），0 读 写 连接错 |
| POST /api/links（default） | t2 c20 20s | **13.5** | 1.25s | 1.90s | 0 非 2xx（全部 200），31 超时 |

**Redis 全局 keyspace 观测（正式跳转段，30s）**：hits 增加 497，misses 增加 0。这组全局计数包含各类 Redis 键。按请求统计的数据库查询数见上方 Linux 样本。

### 解读（写路径分解）

1. **基线排除了网络/框架**：health 路径 888.8 QPS、P50 9.9ms，说明 wrk→容器 NAT→应用→Redis 的链路与 Spring MVC 本身远快于业务路径。
2. **同步明细写是跳转吞吐的支配项**：default 13.3 QPS vs no-sync 276.1 QPS（**约 21 倍**）。关掉 `lf_click_log` 同步插入后单请求 P50 从 678ms 降到 31ms，即本机每次 MySQL 提交约 **600ms**。
3. **MQ 发布几乎免费**：no-mq 与 default 相当（13.3 vs 11.6，波动内），异步发布不构成瓶颈。
4. **创建接口同天花板**：13.5 QPS、P50 1.25s、0 错误——创建同样走一次 MySQL 提交，与跳转的支配项一致。
5. **600ms/提交是本机存储路径特性，不是设计缺陷的证据**：同一仓库在 GitHub Actions ubuntu runner（Linux 原生 Docker）上，15 个含大量写库的集成测试 5.6 秒跑完（见 CI 日志），单次提交在 Linux 卷上为毫秒级。本机瓶颈为 Docker Desktop for Windows 的卷存储路径。
6. 高并发（c50）下 default 场景出现 364 次 >2s 超时：写入排队放大尾延迟，与第 2 条结论一致；无 socket/读写错误。

### 原始输出摘要

```text
== bench 0: GET /api/health baseline (t2 c10 10s) ==
     50%    9.88ms / 99% 62.84ms / 8928 requests in 10.04s / Requests/sec: 888.83
== redirect scenario [default] (t2 c10 15s) ==
     50%  677.54ms / 99% 1.31s / 200 requests in 15.07s / Requests/sec: 13.27
== redirect scenario [no-mq] (t2 c10 15s) ==
     50%  678.27ms / 175 requests / Requests/sec: 11.63 (timeout 1)
== redirect scenario [no-sync] (t2 c10 15s) ==
     50%   31.44ms / 99% 689.27ms / 4150 requests / Requests/sec: 276.13
== headline: GET /r/{code} (t4 c50 30s) ==
     50% 1.72s / 99% 2.00s / 449 requests / Requests/sec: 14.92 / timeout 364
     redis delta: hits=497 misses=0 → hit-rate 100.00%
== create: POST /api/links (t2 c20 20s) ==
     50% 1.25s / 99% 1.90s / 272 requests / Requests/sec: 13.53 / Non-2xx: 0 / timeout 31
```

### 已知边界与改进方向

- 本机（Windows 卷）写入吞吐受存储路径限制；Linux 环境部署预期数量级更好（CI 上集成测试的写库吞吐与上方同机对照可佐证）。
- 若需进一步提升跳转吞吐且保持明细能力：批量/异步化 `lf_click_log` 写入（攒批提交）、或切纯异步 + Outbox（见 [点击统计与 Outbox 架构](../architecture/click-outbox-pipeline.md)）。

</details>
