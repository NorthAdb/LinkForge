# docker/

依赖编排文件在仓库根目录 `docker-compose.yml`（MySQL 8 / Redis 7 / RabbitMQ 4.4.1-management-alpine，固定镜像摘要）。

- 起停与数据卷见[快速上手](../README.md#-快速上手)。默认只启动三项依赖，Prometheus 和 Grafana 由 `observability` profile 启用。
- MySQL 与 RabbitMQ 的 Compose 口令通过环境提供。本地可复制 [.env.example](../.env.example) 到 `.env` 并替换示例值。
- schema 初始化：Compose **不挂任何 initdb 脚本**，空数据卷直接起 MySQL；表由应用启动时 Flyway 建（`db/migration`，深化 A6）。存量库见[数据迁移](../README.md#数据迁移flywayv1v21)
- 健康检查已配置（`docker compose ps` 等 healthy），跳转/统计链路的依赖即这三件套

复用旧 RabbitMQ 数据卷前先备份，经过 4.2.9 升级，并保留实际节点名。[升级与恢复](../docs/source-learning/2027-spring-review/batch-5-evidence.md#t14--rabbitmq-升级和冷恢复)
