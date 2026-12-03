# 2027 春招项目第五批验收记录

## T14 · RabbitMQ 升级和冷恢复

本项目使用单节点、持久化 classic 主队列与死信队列。Spring AMQP 和 Java 客户端沿用 Spring Boot 3.3.5 的依赖，协议为 AMQP 0-9-1。实际应用走 correlated confirms 和 mandatory returns，管理端 HTTP 用于夹具操作。

| 阶段 | 固定镜像 | 数据和元数据 |
| --- | --- | --- |
| 旧版和恢复 | `rabbitmq:3.13.7-management-alpine@sha256:606d8c0d6b3c18d1da9afc53bc7cdb2a8d5486df91b5a9830e9e07626c9ae281` | 保留 Mnesia，核对稳定 flags。 |
| 中间升级 | `rabbitmq:4.2.9-management-alpine@sha256:f61cca7e9e3e75a42104d11115e09ad40caf8b938366206df32464d7c2bf2beb` | 同名加载旧卷，启用稳定 flags，核对 `khepri_db` 已启用。 |
| 新版 | `rabbitmq:4.4.1-management-alpine@sha256:e5912b7339fb6562df504f7c3f82da41848890eb587f349980a3576a57c79f44` | Khepri 读取升级后的元数据，队列保持持久 classic。 |

以 2026-12-02 的官方公告为准，4.4 分支社区支持到 2027-07-31。3.13 上已启用实验性 Khepri 的环境走蓝绿迁移。[发布支持](https://www.rabbitmq.com/release-information) · [升级路径](https://www.rabbitmq.com/docs/upgrade) · [Khepri 迁移](https://www.rabbitmq.com/docs/metadata-store/how-to-enable-khepri)

**现有单节点升级步骤**

1. 进入维护窗口，停止所有应用写入、Relay 和消费。记录持久化、已消费 eventId、队列深度、队列类型、版本、flags 与完整节点名。用 `docker inspect -f '{{.Config.Hostname}}' linkforge-rabbitmq` 确认旧容器的实际 hostname，在维护用 `.env` 中设置同样的 `RABBITMQ_NODE_HOSTNAME`。已有自定义节点名或长名模式时保持原配置。
2. 在旧版启用稳定 flags，并确认实验性 `khepri_db` 关闭。停 Broker，冷备整个 `/var/lib/rabbitmq` 卷并备份 MySQL，记录共同截止点和校验哈希。备份和旧镜像保留至验收结束。
3. 沿用同一节点和数据卷，用 `RABBITMQ_IMAGE=<4.2.9 固定镜像>` 启动 Compose 的 rabbitmq 服务。核对队列深度、持久性和类型，执行 `docker compose exec rabbitmq rabbitmqctl enable_feature_flag all`，等待 `rabbitmqctl list_feature_flags name state` 显示 Khepri 启用。之后停止 Broker，用 4.4.1 固定镜像启动，复查队列和消息，再恢复应用。
4. 需要恢复时，把冷备恢复到空卷和独立数据库，用旧版镜像与原节点名启动，核对备份时刻的账本后切换流量。升级窗口后的新事件按留存 Outbox 和稳定 eventId 对账并重投。[官方备份与恢复要求](https://www.rabbitmq.com/docs/backup)

夹具在旧版关闭消费者，保留三条正常确认的持久消息。升级原卷后消费旧事件，再测试正常发送、`312 NO_ROUTE` 与真实确认超时。恢复后重试、重放并核对账本。冷恢复使用空 Broker 卷、独立 MySQL schema 和原节点名，另证备份截止点。

后续依赖分别升级。先在 Java 17 上独立升级 Spring Boot，重点验证 AMQP/JDBC 与认证，再验证 MySQL 8.4 LTS 的双向备份恢复和 Flyway 迁移，最后单独切换 Java 运行时和构建。

Linux Ubuntu 24.04 验收中，3.13.7、4.2.9、4.4.1 都查到主队列为持久 classic，升级前后保留 3 条 ready 消息。4.4.1 消费这三条后，正常发送另一个事件，收到了 `log-5` 的 `312 NO_ROUTE`，并在暂停 Broker 时观测到 `log-6` 的确认超时。恢复后按原 ID 成功补投，重放后明细、去重、日汇总、维度与 Webhook 待投递均为 6；冷恢复到空卷与独立 schema 后，各项回到原备份的 3 条，夹具从恢复开始至校验结束用时 17 秒。[升级、超时和旧环境恢复日志](https://github.com/NorthAdb/LinkForge/actions/runs/46909246574/job/143563783622)

## T15 · 干净 Linux 环境与前端走查

使用 Java 17、Maven、Node.js 22、Docker。在项目根目录运行以下命令。同一提交的发行包供以下各阶段使用。

```bash
mvn -B verify
node scripts/ui-contract-test.mjs
jar="$(find "$PWD/target" -maxdepth 1 -name 'linkforge-*.jar' -print)"
commit="$(git rev-parse HEAD)"
bash scripts/redirect-baseline.sh "$jar" "$commit" prod-smoke
export BROWSER_DEPENDENCIES="$(mktemp -d)"
npm install --prefix "$BROWSER_DEPENDENCIES" --no-audit --no-fund playwright@1.58.2
"$BROWSER_DEPENDENCIES/node_modules/.bin/playwright" install --with-deps chromium
bash scripts/redirect-baseline.sh "$jar" "$commit" console
bash scripts/redirect-baseline.sh "$jar" "$commit" reconcile
bash scripts/redirect-baseline.sh "$jar" "$commit" relay
bash scripts/redirect-baseline.sh "$jar" "$commit" rabbit-migration
```

纯 prod 只开放部署所需接口，管理控制台另用 dev 测试。浏览器登录、创建 `springpreview`、预览、发布。在独立浏览器会话停用，检查过期编辑冲突，随后恢复、回滚、查报表和下载。访客使用独立浏览器上下文提交错误和正确密码，核对错误密码的 401、正确密码的同源继续页和后续 GET 302。既有 HTTP 表单调用的 303 另由集成测试覆盖。清密后复验，删除后查 404，最后退出。

跟踪一次发布与点击，可打开 `routing-console` 截图制品的 `route-version-report.png`，查找 v2 和实际抽中的变体，与发布及访客响应核对。消息恢复可从 `click-reconciliation` 制品的 `manifest.json` 查 eventId，对照 `first/`、`replayed/` 与 `corrupted/` 下的差异表。[四周演示](batch-3-evidence.md) · [Linux 性能对照](../../bench.md)

第一次扩展的 Chromium 演练发现，正确密码提交后 Cookie 已写入，浏览器仍因同源 `form-action` 策略拦截后续跨域目标。本机 Chromium 用两个独立回环端口复现；`2c90973` 为浏览器表单加入同源继续页，保留原 API 响应及 CSP。另一次 Chromium 截图发现报表已有三条、详情仍显示两条，`278db54` 增加同时刷新报表与明细的入口。浏览器回归同时检查两处读到三次访问。[扩展走查失败日志](https://github.com/NorthAdb/LinkForge/actions/runs/46910118339/job/143567680598)

在 Windows Docker Desktop／WSL2 的隔离环境，本机启动三项依赖和 Java 17 发行包，用 Edge 跑完整脚本，确认 v1、v2/B、v5 各一次、刷新后明细也为三条、正确密码到达独立端口的目标页。下载 CSV 与 PNG、签名分享图、清密、删除与退出均通过。脚本结束后清理临时实例。

干净 Linux 同提交 `8c25375` 使用 Maven 全量 532 例（233 个单测、297 个集成、2 个时区用例），包含浏览器继续页与既有 303 契约。Node 控制台契约、纯 prod 冒烟与 Chromium 主线通过。Chromium 实测 v1、v2/B 和 v5 各一次，密码流程实际抵达目标页。Windows Docker Desktop 同一产品代码另通过纯 prod 冒烟，缺 JWT 时退出，恢复路由后发件箱从 PENDING 变 SENT，A/a 是 2/3。[Linux 全量与 prod 证据](https://github.com/NorthAdb/LinkForge/actions/runs/46912851220/job/143572689565) · [Chromium 走查](https://github.com/NorthAdb/LinkForge/actions/runs/46912851220/job/143577032060)

合入主线后，交付提交 `37af7e4` 重新跑遍同一清单。Chromium 在该提交通过，独立对账恢复 3 条已持久化点击并单列 1 次未持久化的 302，双 Relay 的两份投递只聚合 1 次。RabbitMQ 升级后核对 6 条、冷恢复核对 3 条，主线运行的夹具恢复用时为 27 秒。前文 17 秒对应另一轮独立验收。[主线完整 CI](https://github.com/NorthAdb/LinkForge/actions/runs/46917056577) · [主线 Chromium](https://github.com/NorthAdb/LinkForge/actions/runs/46917056577/job/143592623838)

个人贡献可取 `1999451` 的并发停用修复、`7ff7791` 的独立对账、`351f671` 的迁移夹具和 `3c9c979` 的 Chromium 验收扩展。面试与简历以实跑证据为准。
