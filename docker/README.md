# docker/

依赖编排文件位于仓库根目录 [`docker-compose.yml`](../docker-compose.yml)（MySQL 8 / Redis 7 / RabbitMQ 4.4.1-management-alpine，固定镜像摘要）。

- **起停与数据卷**：详见 [本地运行与排错指南](../docs/guides/local-setup.md)。默认仅启动 MySQL、Redis、RabbitMQ 三项依赖；Prometheus 与 Grafana 通过 `--profile observability` 按需启用（见 [可观测性指南](../docs/guides/observability.md)）。
- **环境变量与口令**：MySQL 与 RabbitMQ 的 Compose 口令通过环境提供，本地可复制 [`.env.example`](../.env.example) 为 `.env` 并替换示例值。
- **Schema 初始化**：Compose **不挂载任何 `initdb` 脚本**，空数据卷启动 MySQL 后由应用通过 Flyway（`src/main/resources/db/migration`）自动建表与迁移；存量库迁移说明见 [运维与故障演练指南](../docs/guides/operations-and-drills.md#数据库迁移flyway)。
- **健康检查**：三项依赖均已配置健康检查（`docker compose ps` 等待全部 `healthy`）。
- **旧版 RabbitMQ 数据卷升级**：复用旧版（3.13.x）RabbitMQ 数据卷前请先备份，经 4.2.9 过渡升级并保留原节点名，详见 [RabbitMQ 升级与冷恢复](../docs/guides/operations-and-drills.md#rabbitmq-升级与冷恢复) 与 [迁移验收记录](../docs/study/source-learning/2027-spring-review/batch-5-evidence.md#t14--rabbitmq-升级和冷恢复)。
