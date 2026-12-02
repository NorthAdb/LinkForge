# 2027 春招项目首批验收记录

业务基线为 `03939fab2004f242bc6469ad2c6c2ec6cd29681f`，开发分支从交接提交 `c0b3196` 切出。交接提交的远端检查已通过。[交接 CI](https://github.com/NorthAdb/LinkForge/actions/runs/46858537214)

## T01 · 旧行为与回归

在独立工作树应用 [第三轮探针](round-3-probes.patch)，通过 Testcontainers 启动独立 MySQL 8.0、Redis 7、RabbitMQ 3.13。2026-12-02 用 Windows 上的 JDK 21 运行下列命令，五例通过，表示观察到了基线行为。

```powershell
mvn -B '-Dtest=RoundThreeProbeTest,RoundThreeReturnProbeTest,RoundThreeBusinessProbeTest' test
```

| 输入 | 基线实际输出 | 正式回归 |
| --- | --- | --- |
| 停用成功后释放已读到旧行的标题 PATCH | `HTTP disable=200 status=0; delayed HTTP title PATCH=200 status=1; visitor GET=302` | `ConcurrentDisableIT` 断言保留停用和新标题，访客 GET 为 404。T05 前显式开启 `-Dlinkforge.verify-t05=true`。 |
| 五个唯一事件，键为 A、A、a、a、a | `Injected unique events {A=2, a=3}; report {A=5, a=0}; total=5` | `AbReportIT#variantKeysUseExactCaseInTheConsumerAndReport` 断言明细、变体桶、报告均为 2/3，重放总量仍为 5。 |
| 声明交换机，移除路由绑定，再恢复 | `Unbound: publish returned normally; Rabbit reply=312 NO_ROUTE; AMQP correlationId=null`。绑定后队列收到一条消息。 | `RabbitClickEventPublisherTest` 断言 ack 无退回才成功。发行包冒烟使用真实 Broker 复验退回、退避和原事件消费。 |
| Relay 条件回写命中 0 行 | `CAS rows=0, sent counter=1` | `ClickOutboxRelayTest` 断言 1 行加 1、0 行加 0。 |

### Linux 跳转基线

在隔离工作树构建旧发行包，从开发分支运行夹具。Linux 客户端、应用和依赖通过同一 Docker bridge 通讯。每组重启应用，新建同目标的一条普通短链，先按该组请求方法预热。客户端不跟随跳转，每个样本同时校验 302 和完整 `Location`。MySQL 在预热消费者追平后取起始快照，分别用客户端结束及追平后的计数计算差值。

```bash
git worktree add --detach ../LinkForge-t01-baseline 03939fa
(cd ../LinkForge-t01-baseline && mvn -B -DskipTests package)
REQUESTS=500 WARMUP=100 CONCURRENCY=10 bash scripts/redirect-baseline.sh \
  "$(cd ../LinkForge-t01-baseline && pwd)/target/linkforge-3.0.0.jar" 03939fa dev
```

## T02 · 纯 prod 启动与冒烟

用发行包启动前，按部署环境提供 MySQL、Redis、RabbitMQ 连接和 JWT 密钥。以下变量中的尖括号值为占位符。已有账号的环境可以设置 `LINKFORGE_BOOTSTRAP_ENABLED=false` 并省略初始化密码。JWT 至少 32 字节。需要采集 Prometheus 时设置单独的 scrape token。

```bash
export SPRING_PROFILES_ACTIVE=prod
export SPRING_DATASOURCE_URL='jdbc:mysql://<mysql-host>:3306/linkforge?serverTimezone=Asia/Shanghai'
export SPRING_DATASOURCE_USERNAME='<mysql-user>' SPRING_DATASOURCE_PASSWORD='<mysql-password>'
export SPRING_DATA_REDIS_HOST='<redis-host>' SPRING_DATA_REDIS_PORT=6379
export SPRING_DATA_REDIS_PASSWORD='<redis-password>'
export SPRING_RABBITMQ_HOST='<rabbit-host>' SPRING_RABBITMQ_PORT=5672
export SPRING_RABBITMQ_USERNAME='<rabbit-user>' SPRING_RABBITMQ_PASSWORD='<rabbit-password>'
export JWT_SECRET='<random-key-at-least-32-bytes>'
export LINKFORGE_BOOTSTRAP_PASSWORD='<initial-password>'
export LINKFORGE_IDEMPOTENCY_PEPPER='<random-password-fingerprint-pepper>'
export LINKFORGE_METRICS_SCRAPE_TOKEN='<random-scrape-token>'
java -Duser.timezone=Asia/Shanghai -jar target/linkforge-3.0.0.jar
```

本地或 CI 可用下列命令从空库运行发行包冒烟，依赖和凭证均为一次性夹具。该流程先验证缺少 JWT 的启动错误，随后通过访客 302、Outbox、消费者、DLQ 和 HTTP 报表验证纯 prod 的配置绑定。

```bash
mvn -B -DskipTests package
bash scripts/redirect-baseline.sh "$PWD/target/linkforge-3.0.0.jar" "$(git rev-parse HEAD)" prod-smoke
node scripts/ui-contract-test.mjs
```

## T03 · 回写语义

每次发布生成独立的 Spring AMQP `CorrelationData`，消息仍使用稳定的 `eventId`。ack 并且无退回时 Relay 才尝试转 SENT。超时、nack 或退回进入既有退避。Prometheus `linkforge_outbox_sent_total` 仅计入本实例实际完成的 PENDING → SENT 转换。

## T04 · 存量窗口

V16 保留历史桶值，为变体增加精确字节作为分组与唯一键的组成部分。设备、来源、系统和浏览器维持原有排序规则。V16 在空库直接应用。已有 V15 数据的库需要先备份，再暂停所有写入实例及消费者，执行 V16，随后在同一会话用仍保留的已消费点击明细重建可核对的窗口。

```bash
# V16 已应用。mysql 从运维账号配置读取连接信息。
mysql --login-path=linkforge-maintenance --batch linkforge \
  < ops/sql/rebuild-variant-buckets.sql > variant-repair.tsv
```

输出按租户、短链、日期列出已有桶窗口，包含聚合总量、保留且已消费的明细总量和状态。每个旧折叠桶均能以已消费明细解释的窗口标为 `REBUILT`，可安全重复执行。若明细减少或与原聚合不符，整天的桶保留原记账并标为 `UNRECOVERABLE`。这些窗口的旧标签可能包含已折叠的流量，核查历史报表时用清单定位。
