# LinkForge 面试演示讲稿

> 现场优先讲 **3 分钟投放主线案例**；若时间充裕（10–12 分钟），可按需展开下方的完整五步演示与高频追问。

---

## 3 分钟讲清一个核心案例

围绕同一条短链，依次演示 **规则预览 → 版本发布 → 并发停用冲突 → 安全回滚 → 按实际生效版本归因统计**（v1 → v5）。建议提前准备隔离环境的 Chromium 控制台截图与独立事件对账表作为佐证（见 [浏览器与对账验收](../source-learning/2027-spring-review/batch-3-evidence.md#t11--四周版复跑方式)）。

| 用时 | 现场讲述重点与展示动作 |
|------|------------------------|
| **0:00–0:30** | **问题引入**：“运营在改短链投放规则，另一个人同时停用了该短链。如果更新接口整行覆写，迟到的编辑会把已停用的短链重新上线。”展示回归对比：修复后部分更新仅写提交字段，替换规则必须携带 `expectedVersion`。 |
| **0:30–1:20** | **预览、发布与并发冲突**：在控制台对跨午夜时间窗做只读预览（25% / 75%），发布为 v2；另一会话停用推至 v3；旧编辑页提交收到 HTTP `409`（返回 `currentVersion`），刷新后仍为停用，访客访问 `/r/{code}` 收到 `404`。 |
| **1:20–2:15** | **回滚与跳转一致性**：显式启用推至 v4，从版本历史选 v1 规则回滚生成新版本 v5（保留当前状态与密码）。解释热路径：限流 → Bloom/空值缓存短路 → 查主库当前状态与版本 → 查本地 L1 / SingleFlight 不可变快照 `lf_link_version` → 门禁与抽签。新请求读新版本，已读旧版的在途请求安全完成，热跳转无需重复查询快照表。 |
| **2:15–3:00** | **点击版本归因与收尾**：打开该链的「按版本归因」报表，指出 v1、v2、v5 各自记录的点击与命中变体。强调版本在跳转当下确定并随 Outbox 透传，后续再次发布不会污染历史点击归因。 |

---

## 高频技术追问

1. **消息可靠性与独立对账**
   - 热路径只在同一 MySQL 事务写点击明细与 `lf_outbox`，不直连 RabbitMQ。
   - Relay 开启 Publisher Confirm 与 Mandatory Return，仅在收到 Broker ACK 且未退回时才标记 `SENT`；消费端依赖 `lf_consumed_event` 唯一键实现幂等去重，双 Relay 重复投递也只聚合一次。
   - 通过 `scripts/reconcile-clicks.mjs` 按固定事件集核对明细、Outbox、去重表、日汇总、变体桶与 Webhook；Reconciler 已增加 7 天回看窗口与复合索引防全表扫描。
   - 证据：[独立对账](../source-learning/2027-spring-review/batch-3-evidence.md#t10--已知事件集对账与恢复) · [双 Relay 与积压告警](../source-learning/2027-spring-review/batch-4-evidence.md#t12--双-relay-恢复与积压告警)
2. **单条建链幂等与 Redis 停服**
   - `POST /api/links` 携带 `Idempotency-Key` 时，幂等结果表（Flyway V21）与短链、初始版本在同一 MySQL 事务提交，请求指纹覆盖完整请求体与密码 HMAC。
   - 同键同体在默认 24h 内直接重放原响应（不消耗建链限流），同键异体返回 `409`；即使 Redis 停服仍可稳定重放。CSV 批量导入沿用独立的 Redis 租约幂等。
   - 证据：[单条建链幂等验收](../source-learning/2027-spring-review/p2-create-idempotency-evidence.md)
3. **性能与架构取舍**
   - 谈延迟与吞吐时，直接引用 [Linux 同机跳转对照](../../benchmarks/redirect-benchmark.md#linux-同机跳转对照)（注明 2 CPU / 1 GiB 限额、并发 10、1500 样本、P95/P99 与 SQL 计数），不报无依据的“万级 QPS”。
   - 解释架构加固：Bloom 与空值缓存前置挡无效码、不可变 `(linkId, linkVersion)` 路由快照走本地 Caffeine L1 + SingleFlight 消除快照表重复查询，同时保留对 `lf_short_link` 的轻量状态读取以保障停用/过期强实时性。
4. **安全防线细节**
   - **API Key 权限边界**：`ROLE_API_KEY` 严格限制在 `/api/links/**`，调用 `/api/auth/logout-all` 或 `/api/auth/change-password` 直接拒绝 `403`。
   - **Webhook SSRF 防护**：Apache HttpClient 5 + 自定义 `DnsResolver`，单次 DNS 解析、全 IP 校验拒绝私网/环回/元数据/CGNAT/ULA 后只连已校验 IP，保留原 Host/SNI/TLS 证书校验且禁重定向。
   - **客户端 IP 与密码链**：`trustXff=true` 取 `X-Forwarded-For` 最右侧可信代理项并校验 IP 字面量、全局限长 64 字符；密码链先两级限流再 BCrypt，畸形解锁 Cookie 优雅拒绝不报 500。

---

## 现场口述红线（避免夸大或失准）

- **不报脱离环境的 QPS**：谈性能一律附带容器规格与并发参数；提及早期 Windows 13→276 QPS 时说明是 2026-10-24 WSL2 卷写路径分解，不是当前 Linux 成绩。
- **不宣称未做能力**：明确不做 Geo 地区分流、自定义域名、公网多机房、独立 SPA、Webhook 出口代理/端口白名单、租户成员管理控制台 UI，以及 CSV 导入进程中点崩溃的严格恰好一次。
- **不现场构造真实 SSRF 攻击**：SSRF 防护通过架构设计、`PinnedHttpSender` 实现与 `WebhookRebindingIT` 说明，不现场改 hosts 或探测内网。
- **按真实执行口径引用验证**：本地演练以当场实际输出（`SMOKE OK` / `FAULT DRILL OK`）或 CI 流水线记录（Maven Testcontainers + Playwright Chromium + 对账/迁移作业）为准。

---

## 完整功能现场演示（10–12 分钟可选脚本）

### 上场前检查清单

- [ ] 根目录已从 `.env.example` 准备 `.env` 且 `docker compose ps` 中 `mysql`、`redis`、`rabbitmq` 均为 `healthy`
- [ ] 已执行 `mvn -q -DskipTests package`，且在独立终端窗口导入 `.env` 后启动 `java -jar target/linkforge-3.0.0.jar`（监听 `8080`）
- [ ] 确认终端类型：PowerShell 使用下方 PowerShell 段（`curl.exe` + `Get-Content` 导环境变量），Git Bash / macOS / Linux 使用 bash 段
- [ ] `fault-drill.sh` 如需现场实跑，提前演练一次并确认有 `powershell` 与 `MYSQL_ROOT_PASSWORD`；时间紧则直接口播三段隔离结论

### 一键演示命令（登录 → 302 跳转 → A/B 分流 → CSV 部分成功）

**Windows PowerShell**（先在当前窗口导入 `.env`）：

```powershell
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
  $name, $value = $_.Split('=', 2)
  Set-Item -Path "Env:$($name.Trim())" -Value $value
}

# 0. 健康检查与登录
curl.exe -s http://localhost:8080/actuator/health
$body = @{
  tenantName = $env:LINKFORGE_BOOTSTRAP_TENANT
  username   = $env:LINKFORGE_BOOTSTRAP_USERNAME
  password   = $env:LINKFORGE_BOOTSTRAP_PASSWORD
} | ConvertTo-Json
$token = (curl.exe -s -X POST http://localhost:8080/api/auth/login -H "Content-Type: application/json" -d $body | ConvertFrom-Json).data.token

# 1. 建链 + 302 跳转
$link = @{ originalUrl = "https://example.com" } | ConvertTo-Json
$code = (curl.exe -s -X POST http://localhost:8080/api/links -H "Authorization: Bearer $token" -H "Content-Type: application/json" -d $link | ConvertFrom-Json).data.code
curl.exe -s -D - -o NUL "http://localhost:8080/r/$code"

# 2. A/B 权重分流 + 变体维度统计
$abBody = @{
  originalUrl = "https://example.com/default"
  variants = @(
    @{ key = "a"; url = "https://example.com/a"; weight = 1 }
    @{ key = "b"; url = "https://example.com/b"; weight = 3 }
  )
} | ConvertTo-Json -Depth 5
$abCode = (curl.exe -s -X POST http://localhost:8080/api/links -H "Authorization: Bearer $token" -H "Content-Type: application/json" -d $abBody | ConvertFrom-Json).data.code
1..6 | ForEach-Object {
  curl.exe -s -D - -o NUL "http://localhost:8080/r/$abCode" | Select-String -Pattern '^Location:'
}
Start-Sleep -Seconds 5
curl.exe -s -H "Authorization: Bearer $token" "http://localhost:8080/api/links/$abCode/stats/breakdown?dim=variant"

# 3. 批量 CSV 导入部分成功（返回精确文件行号）
$csvPath = Join-Path $env:TEMP 'links-demo.csv'
@'
original_url,title
https://example.com/ok-1,one
https://example.com/ok-2,two
not-a-url,bad
'@ | Set-Content -Encoding ascii -Path $csvPath
curl.exe -s -H "Authorization: Bearer $token" -F "file=@$csvPath" http://localhost:8080/api/links/import
```

**macOS / Linux / Git Bash：**

```bash
set -a && source .env && set +a

# 0. 健康检查与登录
curl -s http://localhost:8080/actuator/health
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"tenantName":"'"${LINKFORGE_BOOTSTRAP_TENANT:-demo}"'","username":"'"${LINKFORGE_BOOTSTRAP_USERNAME:-admin}"'","password":"'"${LINKFORGE_BOOTSTRAP_PASSWORD}"'"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["token"])')

# 1. 建链 + 302 跳转
CODE=$(curl -s -X POST http://localhost:8080/api/links \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"originalUrl":"https://example.com"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["code"])')
curl -s -D - -o /dev/null "http://localhost:8080/r/$CODE"

# 2. A/B 权重分流 + 变体维度统计
AB_CODE=$(curl -s -X POST http://localhost:8080/api/links \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"originalUrl":"https://example.com/default","variants":[{"key":"a","url":"https://example.com/a","weight":1},{"key":"b","url":"https://example.com/b","weight":3}]}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["code"])')
for i in 1 2 3 4 5 6; do curl -s -D - -o /dev/null "http://localhost:8080/r/$AB_CODE" | grep -i '^Location:'; done
sleep 5
curl -s -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/links/$AB_CODE/stats/breakdown?dim=variant"

# 3. 批量 CSV 导入部分成功（第 4 行为坏 URL）
cat > /tmp/links-demo.csv <<'CSV'
original_url,title
https://example.com/ok-1,one
https://example.com/ok-2,two
not-a-url,bad
CSV
curl -s -H "Authorization: Bearer $TOKEN" -F file=@/tmp/links-demo.csv http://localhost:8080/api/links/import
```

### 故障演练与可观测展示（可选）

- **三段故障隔离演练**：`bash scripts/fault-drill.sh`（独立占用 `8083` 端口），验证 Redis 停服、Webhook 5xx 重试、MySQL 只读下主链路 302 依然可用（终行 `FAULT DRILL OK`）。
- **Grafana SLO 看板**：若提前启动了 `docker compose --profile observability up -d`，可打开 `http://127.0.0.1:3001` 展示「LinkForge SLO」看板，或直接翻阅 [`docs/guides/observability.md`](../../guides/observability.md) 中的三张看板截图。
