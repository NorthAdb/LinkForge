# 运维、迁移与故障演练指南

本指南覆盖 LinkForge 的数据库迁移（Flyway）、RabbitMQ 版本升级、自动化故障与对账演练脚本、CI 质量门禁以及 `prod` 生产收紧配置。

---

## 自动化验证与故障演练脚本

仓库 `scripts/` 目录提供可直接复跑的端到端与混沌演练脚本（均为 bash；Windows 请使用 Git Bash 执行，应用需先完成 `mvn -q -DskipTests package`）。

| 脚本 | 验证目标 | 预期通过标志 |
|------|----------|--------------|
| `scripts/smoke.sh` | 健康检查、注册/登录、建链、302 跳转、缓存命中与禁用 404 | `SMOKE OK` |
| `scripts/mq-drill.sh` | 同步写开启时停止 RabbitMQ：确认 302 跳转不受影响，恢复 MQ 后统计自动追平 | `MQ DRILL OK` |
| `scripts/outbox-drill.sh` | 另起独立实例并关闭同步写，停止 RabbitMQ 确认事件留存 `lf_outbox`，恢复后完整补投并回填明细 | `OUTBOX DRILL OK` |
| `scripts/fault-drill.sh` | 三段故障隔离演练：<br>1) **Redis 停服**：302 正常、MySQL 建链幂等可用、恢复自愈<br>2) **Webhook 5xx/超时**：退避重试直至 `FAILED`，不阻塞 302<br>3) **MySQL 只读**：写 API 失败，GET 302 仍成功（点击记账 fail-open） | `FAULT DRILL OK` |
| `scripts/reconcile-clicks.mjs` / `click-reconciliation-drill.sh` | 基于已知事件集独立对账：核对 `lf_click_log`、`lf_outbox`、`lf_consumed_event`、`lf_click_daily`、变体分桶与 Webhook 投递 | 差异为 0 |
| `scripts/dual-relay-drill.sh` | 双实例 Relay 并发恢复与“已确认未回写”故障复演：验证消费端幂等去重与积压告警触发 | 聚合计数严格一致 |
| `scripts/ui-contract-test.mjs` | 单文件控制台 API 契约与表单行为回归测试 | 全部通过 |
| `scripts/route-console-browser.mjs` | Playwright / Chromium 真实浏览器回归：规则预览、版本发布、并发停用 409、回滚与版本归因 | 全部通过 |

**运行示例：**

```bash
# 基础冒烟（依赖窗口 A 已运行的应用）
bash scripts/smoke.sh

# 故障与恢复演练（脚本会自动启停容器或独立端口实例，并在 trap 中恢复环境）
bash scripts/mq-drill.sh
bash scripts/outbox-drill.sh
bash scripts/fault-drill.sh
```

> 说明：`fault-drill.sh` 的 Webhook 5xx 桩依赖本机 `powershell`（缺少时该段标记 `SKIP`），MySQL 只读段需 `.env` 提供 `MYSQL_ROOT_PASSWORD`。

---

## 数据库迁移（Flyway）

Schema 全部版本化管理于 `src/main/resources/db/migration/`（V1–V23），应用启动时自动执行迁移（`baseline-on-migrate=true`）。`db/schema.sql` 仅作历史参考，不再自动执行。

### 迁移路径

- **全新数据卷**：直接启动应用，Flyway 自动按序执行全量脚本建表与建索引。
- **v1.0.0 存量库（已有基础表但无 `flyway_schema_history`）**：启动时自动记录 baseline（version 1）并从 V2 起增量迁移；也可单独运行 `scripts/migrate.sh`。
- **版本升级注意事项**：
  - 升级到包含 **V21（单条建链幂等表）** 的版本前，建议先暂停旧实例的建链写入再启动新版本；切换窗口内保留旧 Redis 数据与密码指纹配置，MySQL 未命中时会自动回退读取 Redis 中未过期的旧幂等结果。
  - **V16** 修复了变体分桶排序规则（大小写敏感）；存量异常合并窗口的离线修复脚本位于 `ops/sql/rebuild-variant-buckets.sql`。

### 关键迁移清单（V1–V23）

| 版本 | 变更内容 |
|------|----------|
| **V1–V6** | 租户/用户/短链/点击明细/日汇总基础表、`lf_outbox` 与 `lf_consumed_event`、短码大小写敏感排序规则（`utf8mb4_0900_bin`）、维度预聚合表 `lf_click_dim_daily`、API Key 与 Webhook 表 |
| **V7–V10** | 密码短链 `access_password_hash`、API Key `scope` 与用户 `tenant_role`、Webhook 聚合缓冲表 `lf_webhook_agg_buffer`、A/B 变体表 `lf_link_variant` 与点击表 `variant` 列 |
| **V11–V15** | `token_version` / `must_change_password` / `lf_refresh_token`、租户邀请表 `lf_tenant_invitation`、标签 `tags` 与动态路由 `match_rule`、恶意域名表 `lf_malicious_host`、Webhook 聚合冲刷序列表 `lf_webhook_flush_state` |
| **V16–V20** | 变体维度桶排序规则修复、短链当前版本号与 `lf_link_version` 不可变快照表、点击与 Outbox 实际生效版本归因列、积压监控查询索引 |
| **V21** | 单条建链事务幂等结果表（`lf_create_idempotency`），与建链和初始版本同事务提交 |
| **V22** | 查询复合索引优化：`lf_short_link (tenant_id, created_by, deleted, id)` 加速租户内列表分页；`lf_click_log (event_id, clicked_at, id)` 支撑有界窗口的索引化对账查询 |
| **V23** | 多实例租约与统计覆盖索引（`V23__p2_lease_and_indexes.sql`）：为 `lf_outbox` 与 `lf_webhook_delivery` 新增 `locked_until` 列及 `(status, locked_until, id)` 租约索引；新增 `lf_webhook_delivery (endpoint_id, id)` 与 `lf_click_log (link_id, clicked_at, ip)` 覆盖索引 |

---

## RabbitMQ 升级与冷恢复

默认 `docker-compose.yml` 使用固定镜像摘要的 `rabbitmq:4.4.1-management-alpine`。

- **全新部署**：直接使用 Compose 默认镜像启动，无需额外操作。
- **复用旧版（3.13.x）持久化数据卷**：
  1. 停止应用与旧 RabbitMQ，完整备份数据卷与定义导出。
  2. 保持原 Erlang 节点名（`RABBITMQ_NODENAME`），先经 **RabbitMQ 4.2.9** 过渡启动并完成特性标志（feature flags）升级。
  3. 再升级至 **4.4.1** 并确认队列、交换机与持久化消息完整恢复。
- 详细过渡步骤、冷恢复命令与校验日志见 [RabbitMQ 升级与冷恢复验证记录](../study/source-learning/2027-spring-review/batch-5-evidence.md#t14--rabbitmq-升级和冷恢复)（对应 CI 任务 `rabbit-migration`）。

---

## 生产配置收紧（`prod` Profile）

启动时设置 `SPRING_PROFILES_ACTIVE=prod`，自动启用以下安全收紧：

1. **管理端点最小暴露**：`/actuator/health` 详情收紧为 `when_authorized`，不向匿名调用暴露内部拓扑。
2. **关闭开发界面**：自动禁用 Swagger UI / OpenAPI（`/swagger-ui/**`、`/v3/api-docs/**`）及内置单文件控制台路由，对应路径返回拒绝。
3. **强制显式凭据**：数据库、RabbitMQ、JWT 密钥、Metrics 抓取令牌与 Webhook 加密主密钥均通过环境变量注入，无代码内硬编码默认值。
4. **可信反代配置**：仅在部署于可信反向代理（如 Nginx / Envoy）之后时才启用 `LINKFORGE_TRUST_XFF=true`，否则默认取 socket 直连地址防限流绕过。

---

## CI 质量门禁（`.github/workflows/ci.yml`）

每次推送 `main` / `feat/**` / `fix/**` 或发起 Pull Request 时，GitHub Actions 自动执行 **5 个常规质量门禁作业**，另配 **1 个按需触发的同机性能对照作业**（共 6 个 Job）：

1. **`build`**：`mvn -B verify`（600+ 单元与 Testcontainers MySQL/Redis/RabbitMQ 集成测试）+ `node scripts/ui-contract-test.mjs` + 纯 `prod` 发行包冒烟。
2. **`route-console`**：Ubuntu + Playwright/Chromium 真实浏览器回归（规则预览、发布、冲突、回滚、归因）。
3. **`click-reconciliation`**：隔离环境下的点击恢复与独立事件对账。
4. **`dual-relay`**：双 Relay 实例并发恢复与积压告警验证。
5. **`rabbit-migration`**：RabbitMQ 跨版本过渡升级与冷恢复验证。
6. **`linux-redirect-comparison`**（手动 `workflow_dispatch` 或提交信息含 `[perf]` 时触发，常规 push 自动跳过）：同机交替压测对比与慢库回源放大验证。
