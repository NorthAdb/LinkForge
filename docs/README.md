# LinkForge 文档中心

欢迎查阅 LinkForge 产品文档。文档按阅读角色分为**架构设计**、**运行与运维指南**、**技术参考**、**性能与路线图**四大板块；个人学习笔记、源码精读课程与面试素材已独立归档于 [`docs/study/`](study/README.md)。

---

## 🧱 架构设计 (`docs/architecture/`)

| 文档 | 内容概览 |
|------|----------|
| [路由、缓存与版本一致性](architecture/redirect-and-versioning.md) | 跳转 302 热路径、Bloom 原子重建、不可变版本快照 L1 + SingleFlight、乐观锁发布/回滚、动态条件路由与批量 CSV 导入 |
| [点击统计与 Outbox 管道](architecture/click-outbox-pipeline.md) | Transactional Outbox、RabbitMQ Confirm/Return 投递、消费端幂等与维度预聚合、有界窗口对账安全网与统计口径分层 |
| [安全、鉴权与门禁设计](architecture/security-and-auth.md) | Access/Refresh 原子轮换、JWT-only 敏感接口隔离、租户 RBAC 护栏、滑动窗口 Lua 限流、右侧 XFF 解析、密码短链、域名门禁与 SSRF 钉死 Webhook |

## 🚀 运行、运维与观测 (`docs/guides/`)

| 文档 | 内容概览 |
|------|----------|
| [本地运行与排错指南](guides/local-setup.md) | macOS / Linux / Git Bash / Windows PowerShell / Docker 完整启动、端到端冒烟与常见坑排查 |
| [运维、迁移与故障演练](guides/operations-and-drills.md) | `smoke.sh` / `fault-drill.sh` / `outbox-drill.sh` / 独立对账演练、Flyway V1–V23 迁移、RabbitMQ 4.4.1 升级冷恢复、`prod` 收紧与 CI 作业说明 |
| [可观测性与 SLO 监控](guides/observability.md) | 令牌守卫 Prometheus、Grafana 自动 Provision 看板截图、最老积压告警规则与 `X-Correlation-Id` 日志关联 |

## 📖 技术参考 (`docs/reference/`)

| 文档 | 内容概览 |
|------|----------|
| [REST API 参考](reference/api-reference.md) | 认证会话、租户成员、短链 CRUD/导入导出/QR、规则预览与版本回滚、统计与 A/B 诊断、API Key、Webhook 与公开跳转接口 |
| [配置参考](reference/configuration.md) | 全量环境变量按领域分组（含必填项、默认值、限流、缓存、对账窗口与 `prod` 开关） |
| [指标参考](reference/metrics.md) | 全量 Micrometer / Prometheus 指标名称、标签与低基数约束 |
| [变更日志 (Changelog)](reference/changelog.md) | 按里程碑汇总的架构演进、功能交付与安全修复记录 |

## 📊 压测与路线图 (`docs/benchmarks/` · `docs/roadmap/`)

| 文档 | 内容概览 |
|------|----------|
| [性能压测与同机对照](benchmarks/redirect-benchmark.md) | 同机 Linux 交替压测（P95/P99、有效吞吐、SQL 计数、慢库回源放大）及历史 Windows 写路径分解 |
| [路线图与待办 (Backlog)](roadmap/backlog.md) | 明确非目标（Non-Goals）、开放演进项与近期闭环里程碑 |

## 🎓 学习笔记与面试归档 (`docs/study/`)

- [学习与面试资料索引](study/README.md)：包含 LinkForge `v3.1.0` 9 章全景源码串联教材与 128 题映射（`handbook/`）、无屏技术面口述与简历（`interview/`）、阶段验收证据（`evidence/`）及历史开发日志（`progress.md`）。
