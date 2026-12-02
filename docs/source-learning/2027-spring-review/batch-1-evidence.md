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

将正式回归复制到旧版工作树后，在 Linux 上运行 9 例，4 例按预期失败，运行错误为 0。断言差异分别为停用状态 `0 → 1`、报表 `{A=2,a=3} → {A=5,a=0}`、两次回写计数 `1 → 2`，以及退回场景缺少预期异常。两端的依赖和运行命令见作业日志。[改前红测](https://github.com/NorthAdb/LinkForge/actions/runs/46866128679/job/143407867717)

### Linux 跳转基线

在隔离工作树构建旧发行包，从开发分支运行夹具。Linux 客户端、应用和依赖通过同一 Docker bridge 通讯。每组重启应用，将 100% 流量发给同一条新建普通短链，目标为 `https://example.com/redirect-baseline`。客户端在 302 结束请求，每个样本同时校验状态和完整 `Location`。MySQL 在预热消费者追平后取起始快照，分别用客户端结束及追平后的计数计算差值。

```bash
git worktree add --detach ../LinkForge-t01-baseline 03939fa
(cd ../LinkForge-t01-baseline && mvn -B -DskipTests package)
export RABBIT_IMAGE=rabbitmq:3.13.7-management-alpine@sha256:606d8c0d6b3c18d1da9afc53bc7cdb2a8d5486df91b5a9830e9e07626c9ae281
REQUESTS=500 WARMUP=100 CONCURRENCY=10 bash scripts/redirect-baseline.sh \
  "$(cd ../LinkForge-t01-baseline && pwd)/target/linkforge-3.0.0.jar" 03939fa dev
```

2026-12-02 的验收样本取自同一台 GitHub Ubuntu 24.04 runner。宿主为 AMD EPYC 7763、4 vCPU、约 15.6 GiB，Linux `7.0.0-1020-azure` x86_64。应用为 Temurin `17.0.21.1+2`，限 2 CPU / 1 GiB，堆 256–512 MiB。MySQL 限 2 CPU / 2 GiB，数据目录为 tmpfs。Redis、RabbitMQ、Node 客户端各限 1 CPU，内存分别为 256、768 和 256 MiB。镜像 ID、warmup 和 SQL 原文随日志保存。[Linux 基线原始输出](https://github.com/NorthAdb/LinkForge/actions/runs/46865690982/job/143406334461)

每组并发 10，先预热 100 次，再采样 500 次。

| 场景 | 有效请求 | P95 / P99（ms） | 有效请求/s | 解析 SELECT | 客户端结束时同步明细 / Outbox INSERT | 客户端结束时消费回填明细 / 日汇总 / 维度 SQL |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 热 HEAD | 500/500 | 63.71 / 76.42 | 273.62 | 146 | 0 / 0 | 0 / 0 / 0 |
| 默认 GET | 500/500 | 80.63 / 91.75 | 203.02 | 192 | 499 / 499 | 0 / 126 / 504 |
| 仅 Outbox GET | 500/500 | 73.65 / 88.46 | 225.54 | 196 | 0 / 500 | 109 / 109 / 436 |

追平后，两个 GET 场景各有 500 次去重插入、500 次日汇总、2,000 次维度写入。夹具独立查表并核对 HTTP，两个 GET 场景各有 600 条明细和 600 条 Outbox（含预热），HEAD 两表均为 0，报表分别为 600、600 和 0。默认 GET 的两种语句摘要各记录 499 次，账本核查使用独立行数。前两组曾在本地 Docker Desktop 另行采样。机器内存紧张后，完整对照改在远端 Linux 进行。T13 用同一组负载和资源上限复测，记录 runner 型号及组间波动。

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

Linux CI 在提交 `3bcb8c2` 上完成了 Maven、Node 和发行包冒烟。Maven 通过 233 例单测、282 例集成测试、2 例独立时区测试。唯一跳过项为 T05 的并发停用红测。缺少 JWT 时启动退出并输出 `Reason: JWT_SECRET is required`。提供变量后仅激活 `prod`，创建短链，访客收到正确的 302 和 Location。真实消费后，HTTP 报表捕获一个点击。消费事务失败的事件进 DLQ 一次。[发行包与全量 CI](https://github.com/NorthAdb/LinkForge/actions/runs/46866128679/job/143407868336)

## T03 · 回写语义

每次发布生成独立的 Spring AMQP `CorrelationData`，消息仍使用稳定的 `eventId`。ack 并且无退回时 Relay 才尝试转 SENT。超时、nack 或退回进入既有退避。Prometheus `linkforge_outbox_sent_total` 仅计入本实例实际完成的 PENDING → SENT 转换。

prod 冒烟移除路由绑定后，Broker 退回 `312 NO_ROUTE`，Outbox 保留为 PENDING、attempts=1、sent_at=NULL。恢复绑定后，同一 `eventId` 转为 SENT。该事件在去重表中只有一行，日汇总和报表各计 1。通过真实队列重投原载荷后，原有计数保持不变。改前和改后用同一个回写夹具，模拟两个 Relay 的条件更新分别命中 1 行和 0 行。改后只增加 1。超时用例保留完整 5 秒确认等待。

```text
event=c1946305-3743-4ad6-b4a7-65c5033a0188
Broker: 312 NO_ROUTE
Before binding restored: PENDING 1 NULL
After binding restored:  SENT 1 2026-12-02 11:01:14 (DB UTC)
linkforge_outbox_sent_total{application="linkforge"} 1.0
```

首轮 CI 发现迁移夹具直接比较 JDBC 返回的 `byte[]` 对象，已改比较 `HEX` 的值。另一轮发现缺少 `eventId` 的载荷能进入新发布路径，导致 `PrometheusScrapeIT.backlogGaugesCountTheRows` 的探针行提前转 SENT。已恢复发布前的业务 ID 校验。该轮的 `DimBreakdownIT` 两例通过。[迁移夹具失败日志](https://github.com/NorthAdb/LinkForge/actions/runs/46863589240) · [积压采样失败日志](https://github.com/NorthAdb/LinkForge/actions/runs/46864774249)

## T04 · 存量窗口

V16 保留历史桶值，为变体增加精确字节作为分组与唯一键的组成部分。设备、来源、系统和浏览器维持原有排序规则。V16 在空库直接应用。已有 V15 数据的库需要先备份，再暂停所有写入实例及消费者，执行 V16，随后在同一会话用仍保留的已消费点击明细重建可核对的窗口。

```bash
# V16 已应用。mysql 从运维账号配置读取连接信息。
mysql --login-path=linkforge-maintenance --batch linkforge \
  < ops/sql/rebuild-variant-buckets.sql > variant-repair.tsv
```

输出按租户、短链、日期列出已有桶窗口，包含聚合总量、保留且已消费的明细总量和状态。每个旧折叠桶均能以已消费明细解释的窗口标为 `REBUILT`，可安全重复执行。若明细减少或与原聚合不符，整天的桶保留原记账并标为 `UNRECOVERABLE`。这些窗口的旧标签可能包含已折叠的流量，核查历史报表时用清单定位。

V15 升级夹具的实际清单如下。第二次执行返回同一清单、行 ID、桶值和计数。2026-11-01 的保留明细含一条尚未消费的 A，重建时只使用五条已消费事件。该日从 A=5 恢复为 A=2、a=3。来源维度跨天按原排序规则并桶，`Example.com`、`example.com` 和 `EXAMPLE.COM` 合计 3。空库 prod 冒烟走 V1–V16，Broker 投递五个独立变体事件并逐个重投。明细、维度桶和 HTTP 报表均为 A=2、a=3，总量 5。[迁移及实投输出](https://github.com/NorthAdb/LinkForge/actions/runs/46866128679/job/143407868336)

| 租户 | 短链 | 日期 | 原聚合 | 保留已消费明细 | 状态 |
| ---: | ---: | --- | ---: | ---: | --- |
| 1 | 7 | 2026-11-01 | 5 | 5 | REBUILT |
| 1 | 7 | 2026-11-02 | 4 | 1 | UNRECOVERABLE |
| 1 | 7 | 2026-11-03 | 3 | 0 | UNRECOVERABLE |
