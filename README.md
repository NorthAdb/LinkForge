# LinkForge

![CI](https://github.com/NorthAdb/LinkForge/actions/workflows/ci.yml/badge.svg)
![release](https://img.shields.io/badge/release-v3.0.0-blue)
![Java](https://img.shields.io/badge/Java-17-orange)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.3.5-6DB33F)
![MySQL·Redis·RabbitMQ](https://img.shields.io/badge/MySQL%20%C2%B7%20Redis%20%C2%B7%20RabbitMQ-8%20%C2%B7%207%20%C2%B7%203.13-informational)
![tests](https://img.shields.io/badge/tests-508%20%28226%2B280%2B2%29-brightgreen)

多租户短链与点击分析。**v3.0.0 功能冻结**（2026-11-08，运营者萧北确认）：产品代码停在审计祖先 `3f545cc`，独立复审 Gate M1–M8 为 **PASS_WITH_NITS**，`mvn -B verify` **508/508**。后续开发范围已记录在[4–6 周春招任务书](docs/source-learning/2027-spring-review/development-plan.md)。

v2.0.0 把短链、302、缓存、Outbox、滑窗限流、API Key 和 Webhook 做完。3.0.0 在这之上收成现在这套：access 1 小时加 refresh 轮换；邀请加入与 ADMIN/MEMBER；variant 的 `matchRule` 先收窄再抽签；A/B 报告在条件路由或窗口内改过配置时返回 `NOT_APPLICABLE`；管理员重置会强制改密，并撤销该成员全部 API Key；聚合冲刷用单调 `flush_seq`；创建幂等指纹含访问密码的 HMAC（v2）；控制台有强制改密页和邀请接受。Flyway 停在 **V1–V15**。Spring Boot 父版本仍是 **3.3.5**，OpenAPI `info.version` 跟 pom 的 build-info 走，不另写一套版本号。

面向 2027 春招实习简历项目：用真实路径练 **MySQL / Redis / RabbitMQ / JWT**，业务壳是短链创建与 302 跳转。
本仓库为**自研骨架**，不是对任何开源短链项目的换皮。每个模块都写明「诚实边界」——能做到什么、明确不做什么。

> 压测声明：README 与 `docs/bench.md` 中的性能数字是 **Windows 历史实测**（2026-10-24，固定窗口限流时期，早于 3.0.0），**不是本版成绩，也不是 Linux 性能**。B10 Linux bench **仍未跑**。3.0.0 不补任何新 QPS。
>
> 复审接受的披露：控制台没有真实浏览器手点（证据是 Node 合同测试和 HTTP 集成）；CSV 导入的进程崩溃恢复不宣称恰好一次；`DimBreakdownIT` 历史上偶发不稳。这三件不改变 Gate 通过。

## 目录

- [功能总览](#-功能总览)
- [快速上手](#-快速上手)
- [架构总览](#-架构总览)
- [模块详解](#-模块详解)
- [配置参考](#️-配置参考)
- [指标参考](#-指标参考)
- [测试与质量](#-测试与质量)
- [性能与压测](#-性能与压测)
- [待办与后续](#️-待办与后续)
- [版本历史](#-版本历史)

## ✨ 功能总览

| 域 | 能力 | 模块章节 |
|------|------|------|
| 认证 | access 1 小时 + refresh 30 天轮换（重用即撤族）；IP + 账号双限流；邀请加入、ADMIN/MEMBER、最后 ADMIN 护栏；管理员重置会强制改密并撤销该成员全部 API Key | [认证与多租户](#认证与多租户) |
| 短链 | CRUD、自定义短码（区分大小写）、过期/禁用、创建幂等（请求指纹防误用、重放不烧限流）、并发不撞码、CSV 导出、QR 物料 + 短时分享链、UTM 写时合并、**标签 + 关键词检索** | [短链管理](#短链管理)、[物料与投放](#物料与投放c1qr--utm) |
| 短链 | A/B 权重分流：一码多目标（≤10）。`matchRule`（设备/语言/时间窗）先收窄再抽签；拟合诊断在条件路由或窗口内改过配置时返回 `NOT_APPLICABLE`，不给失真结论 | [A/B 权重分流与批量导入](#ab-权重分流与批量导入c3) |
| 短链 | 批量 CSV 导入：POST /api/links/import 同步 multipart ≤100 行，部分失败返回文件行号+原因，专用 import 限流 | [A/B 权重分流与批量导入](#ab-权重分流与批量导入c3) |
| 跳转 | 302 + HEAD 探测；五层读取防护（限流→Bloom→空值缓存→L1/L2→singleflight） | [跳转读取路径](#跳转读取路径五层防护) |
| 限流 | Redis 滑动窗口日志（精确计数、Redis TIME 时钟、Retry-After）+ 日固定配额 | [限流体系](#限流体系b6滑动窗口) |
| 统计 | 同事务 Outbox + Relay 投递 + 幂等消费 + 断链自动追平；精确 UV；设备/来源维度；**原始点击 CSV 导出（10 万行上限）** | [点击统计管道](#点击统计管道a7-transactional-outbox)、[维度分析](#维度分析a8-预聚合) |
| 安全 | BCrypt 密码短链（签名 cookie、先限流后校验）、本地域名名单门禁（BLOCK/WARN，可选 URLhaus 恶意域名 feed 同步，默认关）、非人点击不计 | [密码短链](#密码短链b3)、[域名门禁](#目标域名名单门禁b9)、[非人点击](#非人点击b2预取与预览-bot-照常-302-但不计) |
| 开放 | API Key（哈希存储、USER/TENANT 双 scope）；点击 Webhook（HMAC、AES-256-GCM、SSRF 钉死）。聚合冲刷在单事务里分配单调 `flush_seq`，不因 eventId 撞车丢增量 | [开放能力](#开放能力b4-api-key--b5-webhook) |
| 可观测 | 令牌守卫的 `/actuator/prometheus`、Grafana 自动 provision 看板、积压 gauge | [可观测](#可观测b1-prometheus--grafana) |
| 工程 | Flyway V1–V16；GitHub Actions 验证 Maven、Node 控制台契约与纯 prod 发行包 | [测试与质量](#-测试与质量) |

**冻结后不做**（详见[待办](docs/backlog.md)，只登记、不排期）：成员管理控制台、feed 条数/字节上限、创建幂等的 owner CAS 租约、API Key retention、短码防枚举、实时点击流、Geo。**明确砍掉**：独立前端 SPA（维持单文件控制台）、重定向逐跳校验、熔断框架。AI / PostgreSQL / Supabase / 向量库、Spring Cloud / Seata / 多机房、云公网部署仍不在本仓库。B10 已纳入本期基线与复测。

## 🚀 快速上手

### 前置

| 依赖 | 版本 | 说明 |
|------|------|------|
| JDK | 17 | 运行需 17+（本机 21 可跑 17 字节码） |
| Maven | 3.9+ | 没有本地 Maven 时用下方 Docker 构建路径 |
| Docker Desktop | 任意近期版 | MySQL 8 / Redis 7 / RabbitMQ 3.13 全部容器化 |

### 五步跑通

做完这五步，本机有三个依赖容器，一个占着 8080 的 Java 进程，并且你亲手建出一条短链、看到它 302 跳走。Java 进程在宿主机上跑，不在 Compose 的服务列表里。

用两个终端窗口。窗口 A 停在第 3 步，让应用一直跑。窗口 B 做第 4 步和第 5 步。关掉窗口 A，或者在窗口 A 按 Ctrl+C，8080 上的进程就没了，后面的 curl 会连接失败。

Windows 上的 Cursor 终端、Windows PowerShell、PowerShell 7 用 PowerShell 段。macOS、Linux、Git Bash 用 bash 段。`docker compose` 两边相同。cmd.exe 只把第一步的复制换成 `copy .env.example .env`。后面的 `docker`、`mvn`、`java` 与 PowerShell 相同。cmd.exe 不认识 bash 的 `source` 和 `$TOKEN`。

PowerShell 里的 `curl` 是 `Invoke-WebRequest` 的别名。请求写 `curl.exe`。PowerShell 用反引号续行，不认识 bash 的行末 `\`，也不认识 `TOKEN=$(...)`。把 bash 段粘进 PowerShell，会得到 `is not recognized`。

**1. 启动依赖。** 在仓库根目录执行。这一步只启动 MySQL、Redis、RabbitMQ。它不编译，也不启动应用。

PowerShell：

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
docker compose ps
```

bash：

```bash
test -f .env || cp .env.example .env
docker compose up -d
docker compose ps
```

三条命令各做一件事。

- 第一行只在没有 `.env` 时，从 `.env.example` 复制一份。文件已经存在就什么都不改。覆盖会冲掉你改过的口令。`.env` 在 `.gitignore` 里，不要提交。
- `docker compose up -d` 按 `docker-compose.yml` 在后台启动容器。Compose 自己读 `.env`，只替换这个文件里的 `${...}`。`SPRING_*`、`JWT_SECRET`、`LINKFORGE_*` 不会进容器。`-d` 让命令自己返回，容器继续跑。
- `docker compose ps` 打印当前状态。你要看的是 mysql、redis、rabbitmq 三行都是 `healthy`。

默认这次 `up` 的汇总是 `up 3/3`。这是对的。Prometheus 和 Grafana 在 `observability` profile 里，这次命令不会启动它们。以前用 `docker compose --profile observability up -d` 起过的话，`ps` 仍会列出那两个容器，汇总可以是 5 行。五个容器不是这一步的通过条件。通过条件是三个依赖都 `healthy`。

MySQL 第一次初始化大约 5 分钟。这期间 `ps` 里 mysql 还不是 `healthy`。等到 `healthy` 再做第 3 步。提前启动应用，日志里会是数据源连接失败。

**2. 编译。** 这一步只生成 jar，不启动应用，也不连数据库。

有本机 Maven 时用这一条。PowerShell 里给 `-D` 加引号，否则 PowerShell 会把它当成自己的参数。

```powershell
mvn -q "-DskipTests" package
```

`-q` 把 Maven 的普通日志藏起来，所以成功时窗口往往只有光标回到提示符。`package` 编译并打 jar。`-DskipTests` 跳过测试。测试在第 5 步和 CI 里跑。

没有本机 Maven 时用镜像编译。PowerShell：

```powershell
docker run --rm -v "${PWD}:/app" -v linkforge_m2:/root/.m2 -w /app maven:3.9-eclipse-temurin-17 mvn -B package
```

bash。Git Bash 先关掉自动路径转换，否则 `/app` 会被改成磁盘路径：

```bash
MSYS_NO_PATHCONV=1 docker run --rm -v "$PWD":/app -v linkforge_m2:/root/.m2 -w /app \
  maven:3.9-eclipse-temurin-17 mvn -B package
```

产物是 `target/linkforge-3.0.0.jar`。JDK 17 或更高版本都能编。JDK 21 会按 `pom.xml` 的 `java.version=17` 生成字节码，不必再装一套 JDK 17。

看不到 jar，或 PowerShell 把 `-DskipTests` 报成参数错误时，先确认命令带了引号，并且当前目录是仓库根目录。

**3. 运行。** 在窗口 A 执行。应用不读 `.env` 文件。先把变量放进这个窗口，再启动。换一个窗口就要再导一次。只导入、不执行 `java -jar`，应用不会起来。

PowerShell：

```powershell
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
  $name, $value = $_.Split('=', 2)
  Set-Item -Path "Env:$($name.Trim())" -Value $value
}
java -jar target/linkforge-3.0.0.jar
```

bash：

```bash
set -a
source .env
set +a
java -jar target/linkforge-3.0.0.jar
```

导入那段把 `.env` 里的每一行放进当前窗口的环境变量。它跳过空行和 `#` 注释。这些变量只活在这个窗口里。`java -jar` 启动第 2 步打出来的包，占住这个窗口。默认端口 8080，Spring profile 是 `dev`。

日志里同时出现这两行，才算起来了。

```text
Tomcat started on port 8080 (http)
Started LinkForgeApplication
```

旁边还会有 Flyway 的 `Schema linkforge is up to date`，以及 `bloom seeded`。这是迁移和短码过滤器就绪，不是失败。

`Using generated security password` 是一条 WARN。Spring Security 发现项目没有提供 `UserDetailsService`，就打印了一个内存用户的开发口令。登录不用这串口令。登录用的是 `.env` 里的 `LINKFORGE_BOOTSTRAP_TENANT`、`LINKFORGE_BOOTSTRAP_USERNAME`、`LINKFORGE_BOOTSTRAP_PASSWORD`。

不想先打 jar 时，在同一个已经导出变量的窗口里执行 `mvn spring-boot:run`。它会先编译，再从 `target/classes` 启动，不读上面那个 jar。前台进程用 Ctrl+C 停止。

窗口 A 停在日志上是正常的。开窗口 B 做第 4 步。不要在窗口 A 里粘贴 curl。

**4. 冒烟。** 在窗口 B 执行。应用必须已经在窗口 A 里跑着。这个窗口还没有第 3 步的环境变量，所以要先再导入一次 `.env`。导入只填充 `$env:LINKFORGE_*`。它不会创建 `$token`。`$token` 来自后面的登录响应。导入之后如果直接建链，响应是 `{"code":401,"message":"unauthorized","data":null}`。

把下面整段一次粘进去，等提示符回来。中途按回车会把还没赋值的 `$token` 拿去发请求。

PowerShell：

```powershell
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
  $name, $value = $_.Split('=', 2)
  Set-Item -Path "Env:$($name.Trim())" -Value $value
}

curl.exe -s http://localhost:8080/actuator/health

$body = @{
  tenantName = $env:LINKFORGE_BOOTSTRAP_TENANT
  username   = $env:LINKFORGE_BOOTSTRAP_USERNAME
  password   = $env:LINKFORGE_BOOTSTRAP_PASSWORD
} | ConvertTo-Json
$login = curl.exe -s -X POST http://localhost:8080/api/auth/login -H "Content-Type: application/json" -d $body | ConvertFrom-Json
$token = $login.data.token

$link = @{ originalUrl = "https://example.com" } | ConvertTo-Json
$raw = curl.exe -s -X POST http://localhost:8080/api/links -H "Authorization: Bearer $token" -H "Content-Type: application/json" -d $link
$raw
$created = $raw | ConvertFrom-Json
curl.exe -s -D - -o NUL "http://localhost:8080/r/$($created.data.code)"
```

这段里的命令按顺序做四件事。

- 导入 `.env`，让登录请求带上 bootstrap 租户、用户名和口令。
- `GET /actuator/health` 问应用和三个依赖是否都活着。
- `POST /api/auth/login` 用 bootstrap 账号换 JWT，放进 `$token`。
- `POST /api/links` 建一条指向 `https://example.com` 的短链。最后一条用响应里的 `data.code` 去访问 `/r/{code}`。`-D -` 打印响应头，`-o NUL` 丢掉空正文。

健康检查的正文里要有 `"status":"UP"`，并且 `db`、`redis`、`rabbit` 各自也是 `"status":"UP"`。磁盘数字每次不同，可以忽略。

建链的一次本机成功响应如下。最外层的 `"code":0` 表示业务成功。短码在 `data.code`，不在最外层的 `code`。`id` 和 `data.code` 每次创建都不同。你的响应里这两处换成自己的值即可。

```json
{"code":0,"message":"ok","data":{"id":961,"code":"M0OKvbe","originalUrl":"https://example.com","shortPath":"/r/M0OKvbe"}}
```

跳转要看到这两行。其余的 `X-Frame-Options`、`Cache-Control` 之类是安全响应头，留着即可。

```text
HTTP/1.1 302
Location: https://example.com
```

地址写成 `/r/CODE` 时，`CODE` 只是旧说明里的占位词，库里没有这个短码，响应是 `HTTP/1.1 404`。用创建响应里的 `data.code`。

bash。没有 `python3` 时把下面两处换成 `python`。Windows 上常见的是 `python`。

```bash
set -a
source .env
set +a

curl -s http://localhost:8080/actuator/health

TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"tenantName":"'"${LINKFORGE_BOOTSTRAP_TENANT:-demo}"'","username":"'"${LINKFORGE_BOOTSTRAP_USERNAME:-admin}"'","password":"'"${LINKFORGE_BOOTSTRAP_PASSWORD}"'"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["token"])')

CREATE=$(curl -s -X POST http://localhost:8080/api/links -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"originalUrl":"https://example.com"}')
printf '%s\n' "$CREATE"
CODE=$(printf '%s' "$CREATE" | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["code"])')
curl -s -D - -o /dev/null "http://localhost:8080/r/$CODE"
```

**5. 验证脚本。** 仍在窗口 B，应用仍在窗口 A 跑着。这四个文件是 bash，会自己读 `.env`，所以这里不用再导环境变量。第一次只跑 `scripts/smoke.sh`。它自己做健康检查、登录、建链和 302，成功的最后一行是 `SMOKE OK`。

另外三个会停容器，或再启动一个 Java 进程。`smoke.sh` 通过之后再跑。

- `mq-drill.sh` 在同步写点击开着时停掉 RabbitMQ，确认跳转仍是 302，再启动 RabbitMQ 并等统计追平。
- `outbox-drill.sh` 用第 2 步的 jar 另起一个 8082 端口的实例，并关掉同步写。它停掉 RabbitMQ，确认点击留在 `lf_outbox`，恢复后再追平。
- `fault-drill.sh` 是故障演练，同样依赖第 2 步的 jar 和三个依赖容器。它分三段。Redis 停服，Webhook 返回 5xx 或超时，MySQL 只读。全文成功的最后一行是 `FAULT DRILL OK`。Webhook 那段的 5xx 桩用 PowerShell 的 HttpListener。机器上没有 `powershell` 时，这一段会跳过。MySQL 只读那段缺 `MYSQL_ROOT_PASSWORD` 时也会跳过。只读态的主探针是 `GET /r/{code}`，期望 302。点击记账失败时跳转仍然成功。HEAD 探针是次要断言。

bash：

```bash
bash scripts/smoke.sh
bash scripts/mq-drill.sh
bash scripts/outbox-drill.sh
bash scripts/fault-drill.sh
```

PowerShell 里通常没有 `bash`。Git 默认只把 `Git\cmd` 放进 PATH。打开 Git Bash 跑上面四行，或显式调用 bash：

```powershell
& "C:\Program Files\Git\bin\bash.exe" scripts/smoke.sh
```

脚本每轮注册 2 个用户。注册限流默认 5 次 / 10 分钟。短时间连跑多轮会撞限流，脚本会失败。等窗口过去再跑。

浏览器入口是 `http://localhost:8080/`。那是一个极简控制台，能登录、注册、建链、看列表、启停、删除、看统计、导入导出 CSV、设访问密码、管 API Key 和点击 Webhook。控制台走的是同一套 API，没有另一套接口。接口文档是 `http://localhost:8080/swagger-ui/index.html`。springdoc 生成这个页面，prod profile 下关闭。

**控制台能做的**：被重置密码后先进入强制改密页，改完按服务端合同回登录页；`/?invite=` 打开邀请接受（地址栏上的 token 会立刻抹掉）；设访问密码用页内 modal，不再调用 `prompt()`；打开页面会先用 refresh 恢复会话；CSV 导入走同一条 401 刷新重试；页眉有 logout-all；列表可以按关键词和标签筛。**控制台没有的**（后端有，UI 未做，冻结后只登记）：成员列表、改角色、移除、重置，以及 A/B 报告和原始点击导出的按钮。这些页面没有在真实浏览器里手点过。证据是 `scripts/ui-contract-test.mjs` 和后端集成测试。复审接受这项披露，不把「没手点」说成已验证。

### 常见坑

- **必填环境变量缺失起不来**：`LINKFORGE_BOOTSTRAP_PASSWORD`、`SPRING_DATASOURCE_PASSWORD`、`SPRING_RABBITMQ_PASSWORD`、`JWT_SECRET`（至少 32 字符）没有默认值，Spring 占位符解析失败即退出。
- **PowerShell 不要粘贴 bash 导出**：`source`、`set -a`、行末 `\`、`TOKEN=$(...)` 都会失败。用第 3 步的 `Get-Content` 循环。请求用 `curl.exe`。
- **新窗口直接建链会 401**：第 4 步在另一个窗口做。先导入 `.env`，再登录。导入不会生成 `$token`。`$token` 为空时，`POST /api/links` 返回 `{"code":401,"message":"unauthorized","data":null}`。跳转地址要用创建响应里的 `data.code`。写成 `/r/CODE` 会得到 `HTTP/1.1 404`。
- **MySQL 口令写在数据卷里**：`MYSQL_PASSWORD` 只在卷 `linkforge_mysql_data` 第一次初始化时创建账号。之后只改 `.env`，应用仍会报 `Access denied for user 'linkforge'`（1045，`using password: YES`）。让 `SPRING_DATASOURCE_PASSWORD` 与当初的口令一致。确认可以清空数据时，再执行 `docker compose down -v` 然后重新 `up`。`docker compose stop` 只停容器，卷还在。
- **Linux 上 Prometheus 抓不到宿主机应用**：Compose 已为 Prometheus 配 `host.docker.internal:host-gateway`；自己起容器跑应用/测试时用 `--network host` 并把连接变量指向 `127.0.0.1`。
- **scrape-token 文件权限**（Linux 踩坑实录）：Prometheus 容器内进程（`prom/prometheus` 以 nobody 运行）必须能读 `/etc/linkforge/scrape-token`。宿主机上该文件若是 `600` 且属主是登录用户，容器内读取被拒、target 永久 down。Linux 下 `chmod 644 ops/observability/scrape-token`（Windows / Docker Desktop 不校验 Unix 权限位，无此坑）。文件内容须与 `.env` 的 `LINKFORGE_METRICS_SCRAPE_TOKEN` 逐字一致，末尾不要换行。bash 用 `printf '%s' "$token" > ops/observability/scrape-token`。PowerShell 用 `Set-Content -NoNewline -Path ops/observability/scrape-token -Value $token`。
- **本机开 Clash/Surge fake-IP**：198.18.0.0/15 段会被 Webhook SSRF 防护拒掉，保存公网 webhook 目标返回 400；联调前关 fake-IP 或改 redir-host。
- **jar 名随版本走**：v3.0.0 的产物是 `target/linkforge-3.0.0.jar`。v2.0.0 的 tag 仍对应旧文件名 `linkforge-2.0.0.jar`。

### 2027 春招 · 投放演示

在同一条短链上预览候选、发布、处理并发停用、恢复并回滚，然后在统计页核对每个实际生效版本的点击。另一个命令独立复核同一批已知事件的消息恢复、去重和分桶。[Linux 复跑命令与证据](docs/source-learning/2027-spring-review/batch-3-evidence.md) · [三分钟讲稿](docs/demo-talk.md#2027-春招短讲--3-分钟讲清一个案例)

### 面试 Demo 五步（可照读）

10–15 分钟现场口播（计时、每步说什么、失败了怎么收、哪些数字不要报）见 [docs/demo-talk.md](docs/demo-talk.md)。简历粘贴稿见 [docs/resume.md](docs/resume.md)。

前置同上：compose 三件套 healthy、应用已起、`$TOKEN` 是登录拿到的 JWT。每步 30 秒量级，讲完一步再走下一步。

1. **建链 + 跳转 302**。`POST /api/links` 建 `https://example.com`，用响应里的 `data.code` 请求 `GET /r/{code}`，指给面试官看 `302` 与 `Location`。口播：五层读路径（限流→Bloom→空值缓存→L1/L2→行读）；坚持每请求读 DB 行，禁用/过期永不被旧缓存遮蔽。
2. **A/B 权重分流**。建链请求体带 `variants`（如 `a`/`b` 两条，weight 1 和 3），连刷几次 `GET /r/{code}`，`Location` 在两个目标间按权重变化；再 `GET /api/links/{code}/stats/breakdown?dim=variant` 看两桶计数。口播：门禁/密码/UTM 全留在链层，抽签发生在全部门禁通过后；点击按所抽 key 进 `dim=variant` 分桶。
3. **CSV 导入部分成功**。造 3 行 CSV（两行合法 URL + 一行坏 URL），`curl -H "Authorization: Bearer $TOKEN" -F file=@links.csv http://localhost:8080/api/links/import`，响应里 `successCount=2`、`failures` 带 `row`（文件行号）与 `reason`。口播：逐行走与单链创建同一路径，结构性拒绝先于任何写入，专用 import 限流不占创建配额。
4. **故障演练**（或口播）。`bash scripts/fault-drill.sh`：redis 段停服下跳转仍 302、恢复自愈；webhook 段重试期主链路照常 302；mysql-ro 段只读库下 GET 仍 302——点击记账 fail-open。逐行 `PASS …`，终行 `FAULT DRILL OK`。口播口径一句话：主链路 302 不依赖 Redis / 点击写 / Webhook 任一侧写成功。
5. **SSRF 口播**。投递时一次解析 → 对全部解析地址校验（拒环回/私网/元数据 IP）→ 只向已校验地址建连（httpclient5 + 自定义 DnsResolver，Host/TLS SNI/证书校验保原 hostname）——「校验通过后 DNS 再改」没有第二次解析窗口。诚实边界：端口白名单/出口代理仍后置。

## 🧱 架构总览

```mermaid
flowchart LR
    C[Client / 控制台]
    subgraph APP[Spring Boot 3 · JWT / API Key]
        API[管理 API /api/links /api/auth /api/keys /api/webhooks]
        R[跳转 /r/code —— 限流·Bloom·缓存·门禁·singleflight]
        ST[stats / clicks / breakdown / CSV]
        PROM[/actuator/prometheus 令牌守卫/]
    end
    RD[(Redis\nL2 URL 缓存 · 空值缓存\n滑动窗口限流 · 幂等键)]
    MY[(MySQL\nlf_short_link / lf_click_log\nlf_outbox / lf_webhook_delivery\nlf_click_daily / dim_daily)]
    MQ{{RabbitMQ\nclick.exchange}}
    CONS[Consumer\neventId 幂等]
    AGG[(按天聚合)]
    REC[Reconciler\n仅 sync 开时安全网]
    WH[Webhook Relay\nHMAC 签名投递]
    P[Prometheus] --> PROM
    G[Grafana 看板] --> P

    C --> API --> MY
    API --> RD
    C --> R
    R -->|限流 EVALSHA · 缓存 GET| RD
    R -->|行读 singleflight| MY
    R -->|同事务 明细+outbox| MY
    MY -->|Relay 轮询| MQ --> CONS --> AGG
    CONS --> WH
    MY --> REC --> AGG
    C --> ST --> MY
```

**跳转判定总顺序**（`GET /r/{code}`，HEAD 共用；每步的失败语义互不吞并）：

1. **限流**：按 IP 滑动窗口日志，超限 429 + `Retry-After`
2. **Bloom**：从未存在的码直接 404，不碰缓存与 MySQL
3. **空值缓存**：`linkforge:absent:{code}` 命中 → 404
4. **L1（Caffeine）→ L2（Redis）**：命中只省 URL 字段读取
5. **行读**：每请求读 `lf_short_link` 行（同码并发经 singleflight 合并为一次在途读）；行不存在 → 写空值缓存 + 404
6. **状态/过期判定**：本请求时钟，禁用→404、过期→410（这两种不进空值缓存）
7. **URL 可渲染校验**：脏行一律 410，与缓存命中与否无关
8. **B9 BLOCK** → 403 拦截页（无 Location）
9. **B3 密码门**：无有效凭证 → 200 解锁页（HEAD 401），不计点击
10. **B9 WARN** → 200 警示中间页，`?lf_continue=1` 只跳过 WARN 门
11. **B2 分类**：预取/预览 bot 照常 302 但全链路不计
12. **302 + 记点击**：有 variants 时先按 `matchRule` 收窄候选，再按权重抽签，`Location` 以抽签为准（无一命中则回退全体，见[A/B 权重分流与批量导入](#ab-权重分流与批量导入c3)）；同事务写明细（含所抽 variant）+ outbox → 消费端幂等聚合；记账写库失败 fail-open（meter `linkforge.click.record.failopen`）——302 不变，`linkforge.redirects` 照常 +1

管理 API 的越权访问统一 404（不泄露他人短码存在性）；未携带/无效凭证 401；注册租户名冲突、短码占用 409。

## 🧩 模块详解

### 认证与多租户

**设计**：bootstrap 演示账号 + 开放注册共存（D3）。口令只从环境变量读取，本地示例值只在 `.env.example`。注册按 IP 滑动窗口限流（默认 5 次/10 分钟）。登录同为滑动窗口双桶限流：IP 与账号（租户+用户名）各 5 次/10 分钟，任一桶满即 429；且无论账号是否存在、是否被禁用，失败登录都恰好执行一次 BCrypt 校验，响应时序不泄露账号存在性。

**令牌模型（批次 2a）**：access token 有效期 1 小时（`JWT_EXPIRE_HOURS` 可调），带 `tv`（token_version）claim；登录/注册同时签发 refresh token（30 天，`LINKFORGE_REFRESH_EXPIRE_DAYS`），服务端只存其 SHA-256 哈希。JwtAuthFilter 每请求回查用户行：用户被禁用/删除、`tv` 与库中 token_version 不符，旧 token 下一请求即失效（API Key 同步复查其所属用户状态）。`must_change_password` 置位时（管理员重置密码后），除改密/登出/刷新外的已认证请求一律 403 `PASSWORD_CHANGE_REQUIRED`。**管理员重置同时永久撤销该成员的全部 API Key**（与重置同一事务）；被撤 Key 在改密完成前继续使用会撞同一面 403 墙、改密后回 401，强制改密不再能被既有 Key 绕过（外部审计 M7）。

- **bootstrap**：启动时 `BootstrapDataLoader` 幂等写入演示租户——`LINKFORGE_BOOTSTRAP_TENANT`（默认 `demo`）、`LINKFORGE_BOOTSTRAP_USERNAME`（默认 `admin`）、`LINKFORGE_BOOTSTRAP_PASSWORD`（必填）
- **开放注册** `POST /api/auth/register`：自助创建全新租户及首个用户（即该租户 ADMIN），成功即返 access + refresh；加入**已有**租户不走注册，走下面的邀请接受
- **刷新** `POST /api/auth/refresh`：refresh token 单次轮换（条件更新原子轮换 + 新旧行 replaced_by 互指）；已轮换 token 在 10 秒宽限外被重用即判定泄露——整 family 撤销 + token_version 自增。失败口径统一 401 不区分原因
- **登出** `POST /api/auth/logout`：撤销该 refresh 的 family（幂等、未知 token 同样成功）；access 自然过期前仍有效。`POST /api/auth/logout-all`（需登录）：全部 refresh 撤销 + token_version 自增，access 下一请求即失效。**撤销与轮换同锁原子**（外部审计 M1）：refresh 轮换、单点登出、logout-all、管理员重置、改密、禁用/删除全部在用户行锁内串行，轮换与撤销并发时不会再签出可用的后继 token；token_version 改为 SQL 原子自增、凭据路径只做列级更新
- **改密** `POST /api/auth/change-password`（需登录）：验当前密码后换哈希、清强制改密标记、token_version 自增并撤销全部 refresh（含当前会话，强制重新登录）
- **认证存储故障口径（S/N 波，审计 S4-5）**：凭据复查（JwtAuthFilter 回查用户行、ApiKeyAuthFilter 回查 Key 与所属用户）遇 DB 故障时，两个过滤器回稳定 **503** `{"code":503,"message":"authentication store unavailable","data":null}`——不再逃逸成容器 500，也不会误报成 401「凭据不对」；无凭据的公开请求不查库、不受影响，普通查无/禁用/`tv` 不符仍是原未认证语义

**团队协作（批次 2b）**：租户内两级角色 `ADMIN` / `MEMBER`（注册创办人与 bootstrap 用户为 ADMIN；V12 把存量空角色回填为 MEMBER，读取处容忍空值）。凭据撤销统一走 2a 的机制——过滤器每请求回查用户行 + token_version + refresh 全撤，没有第二套通道：

- **邀请** `POST /api/tenant/invitations`（ADMIN）：创建一次性邀请（默认 MEMBER，可指定 ADMIN；7 天有效，`LINKFORGE_INVITATION_EXPIRE_DAYS`），明文邀请码只在创建响应回显一次、服务端只存 SHA-256，创建人线下转交（无邮件设施）；`GET` 待接受列表（不含任何 token 材料）；`DELETE /api/tenant/invitations/{id}` 撤销
- **接受邀请** `POST /api/auth/accept-invitation`（公开，IP 限流 5 次/10 分钟）：凭邀请码 + 自选用户名/口令在目标租户建号并直接返回登录响应；未知/过期/已撤销/已接受四种失败同一 401（防枚举）；建号与邀请认领在同一事务内，用户名冲突 409 且邀请不被消耗
- **成员管理**（均 ADMIN、限本租户，跨租户 id 一律 404）：`GET /api/tenant/members` 列表；`PATCH /api/tenant/members/{userId}` 改角色或禁用/启用（禁用即 token_version 自增 + refresh 全撤）；`DELETE` 逻辑删除（凭据下一请求全灭，其创建的链接/Webhook 是租户资产保留不动）；`POST /api/tenant/members/{userId}/reset-password` 生成临时密码（只回显一次）+ 置强制改密标记 + 全会话撤销——无邮箱条件下找回密码的落点
- **护栏**：租户最后一个启用中的 ADMIN 不可被降级/禁用/移除，且不可移除自己；成员变更事务的**第一条语句**即对租户行 `SELECT ... FOR UPDATE`，授权判定与 ADMIN 计数全部在锁内以当前读（`FOR UPDATE` 查询）完成——可重复读的旧快照不再参与判定，两位 ADMIN 并发互降/互删时后到者被拒（并发交错由合同测试钉住，外部审计 M2）

### 短链管理

**设计**：短码随机生成靠 `uk_code` 唯一索引兜底，撞码自动重试，并发创建不产生重复短码。**短码区分大小写**（V4 列排序规则 `utf8mb4_0900_bin`，NO PAD——`AbC123` 与 `abc123` 是两个码，尾随空格也不等价）；保留字检查（admin、login、stats、actuator、console、metrics 等，大小写不敏感）防 `ADMIN` 绕过。

**使用**：

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/links` | 创建；可选 `expireAt`（未来）、`customCode`（4–16 位 `[A-Za-z0-9_-]`）、`Idempotency-Key` 头幂等重放（带请求指纹：同 key 异请求 409；重放不占创建限流）、`accessPassword` 设密码保护、`tags`（标签数组，见下）、`variants`（A/B 权重分流，≤10 组 `{key,url,weight,matchRule?}`，见[A/B 权重分流与批量导入](#ab-权重分流与批量导入c3)） |
| GET | `/api/links?page=&size=&keyword=&tag=` | 分页列表（仅本人创建；size 1..100 默认 20）；`keyword` 对短码/标题/目标 URL 子串检索（≤64 字符），`tag` 标签整词筛选，两者可组合 |
| GET | `/api/links/{code}` | 详情（多 `passwordProtected` 布尔与 `variants` 列表） |
| PATCH | `/api/links/{code}` | 改目标 URL / 备注 / 过期时间；设/换密码用 `accessPassword`、清除用 `clearAccessPassword:true`（两者同发 400）；`variants` 整表替换（不传=不动、空数组=清空） |
| POST | `/api/links/{code}/disable` `/enable` | 禁用/启用（过期时间不受影响） |
| DELETE | `/api/links/{code}` | 逻辑删除；**短码永久保留不可复用** |
| GET | `/api/links/{code}/stats?days=7` | 窗口总量（=按天 clicks 之和，与 UV 同窗同源）、精确 UV（按 IP 去重）+ 按天序列；days 1..90。总量/按天/UV 三读在同一可重复读快照事务内完成（S/N 波，审计 S4-1），单次响应自洽、不会读到一半新一半旧的窗口 |
| GET | `/api/links/{code}/stats/breakdown?dim=device\|referer_host\|os\|browser\|variant` | 维度分布（口径是点击数不是 UV） |
| GET | `/api/links/{code}/clicks?page=&size=` | 点击明细（时间/IP/UA/Referer） |
| GET | `/api/links/{code}/clicks/export?days=30` | 原始点击 CSV（窗口 1..90 天；id 游标分批；上限 10 万行，超限末行注释 + `X-Export-Truncated` 头）；单元格做电子表格公式中和（外部审计 M8） |
| GET | `/api/links/{code}/stats/ab-report?days=7` | A/B 分布拟合诊断（每 variant 的观测/期望/份额 + Wilson 95% CI、整体卡方与 p 值、verdict 含 NOT_APPLICABLE 适用性判定，见 A/B 节） |
| GET | `/api/links/export` | CSV（UTF-8 BOM；1 万行上限；支持同样的 `keyword`/`tag` 筛选；哈希/明文永不出现在任何导出；单元格做电子表格公式中和） |
| POST | `/api/links/import` | CSV 批量导入（multipart 字段 `file`；同步处理 ≤100 数据行；部分失败返回文件行号+原因；同样支持 `Idempotency-Key`，见[A/B 权重分流与批量导入](#ab-权重分流与批量导入c3)） |
| GET | `/r/{code}` | 302 跳转（全判定链见上节） |
| HEAD | `/r/{code}` | 探测：302/404/410 与 GET 同档，**不写明细、不发 MQ、不计 UV** |
| POST | `/r/{code}/unlock` | 密码短链解锁表单（见[密码短链](#密码短链b3)） |

**标签与检索（批次 3a）**：`tags` 是链接上的规范化标签集（小写、去重、单标签 `[a-z0-9_-]{1,32}`、最多 10 个），存单列逗号串（本量级不建关联表），更新三态与 variants 同款（不传=不动、空数组=清空）；列表/导出用 `tag` 整词筛选（子串不误命中）、`keyword` 子串检索，二者可组合。

**缓存一致性**：更新/禁用走**写穿 + 1 秒延迟双删**（清并发读旧库行回填的脏值），最终一致窗口约 1 秒、上限为 TTL（默认 3600 秒）。过期链路不依赖缓存（每次跳转都校验 DB 行）。缓存键 `linkforge:code:{code}`；幂等键 Redis 两段式（pending→`v3:<指纹v2>:<code>`）保留 24h，重放先于限流判定、指纹不一致 409（批次 3b）；**指纹含访问密码的 HMAC**（服务端 pepper，`LINKFORGE_IDEMPOTENCY_PEPPER`）——同 key 换密码不再静默重放旧链，存量无密码指纹遇带密码请求一律 409 fail-closed。**创建幂等的并发口径**：settle 之后的重放去重只覆盖**顺序重放**。同 key 的并发首创没有 owner 租约——`pending` 是 5 秒的尽力而为标记（无 owner 校验，Redis 故障即 fail-open）。两个并发请求仍可能都执行，最后由短码唯一索引兜底。带 owner 的 CAS 租约只登记在 backlog，3.0.0 不宣称「同 key 只执行一次」。CSV 导入是另一条合同：同 key 同文件的并发由 owner lease 互斥（同文件 `IN_PROGRESS`、异文件 `REUSED`）；进程在导入中途崩溃靠 TTL 过期后重跑，不宣称崩溃恰好一次。

### 限流体系（B6：滑动窗口）

**设计**：分钟级入口全部为 **Redis ZSET + Lua 滑动窗口日志**——精确计数非近似；只有放行的请求占名额（被拒不占）；窗口时钟取 Redis `TIME`，多实例 JVM 时钟漂移不影响窗口；**不是令牌桶/漏桶**。API Key 日配额保持 **Asia/Shanghai 自然日固定计数**（零点重置）。

| 入口 | 限额（默认） | 调整变量 |
|------|------|------|
| 注册 | 5 次 / 10 分钟 / IP | `LINKFORGE_REGISTER_MAX` `_WINDOW_SECONDS` |
| 登录 | 5 次 / 10 分钟 / IP，且 5 次 / 10 分钟 / 账号（租户+用户名，双桶任一满即拒） | `LINKFORGE_LOGIN_RATE_MAX`、`LINKFORGE_LOGIN_ACCOUNT_RATE_MAX` `_WINDOW_SECONDS` |
| 刷新 | 5 次 / 10 分钟 / IP | `LINKFORGE_REFRESH_RATE_MAX` `_WINDOW_SECONDS` |
| 登出 | 5 次 / 10 分钟 / IP | `LINKFORGE_LOGOUT_RATE_MAX` `_WINDOW_SECONDS` |
| 接受邀请 | 5 次 / 10 分钟 / IP | `LINKFORGE_ACCEPT_INVITATION_RATE_MAX` `_WINDOW_SECONDS` |
| 创建（含自定义码） | 30 次 / 分钟 / 用户 | `LINKFORGE_CREATE_RATE_MAX` `_WINDOW_SECONDS` |
| 导入 | 5 次 / 分钟 / 用户（整次请求计一次，不占创建配额） | `LINKFORGE_IMPORT_RATE_MAX` `_WINDOW_SECONDS` |
| 跳转 | 300 次 / 分钟 / IP | `LINKFORGE_REDIRECT_RATE_MAX` `_WINDOW_SECONDS` |
| 解锁 | 5 次/300s 同 IP 同码 + 50 次/300s 同码 | `LINKFORGE_LINK_ACCESS_UNLOCK_*` |
| API Key | 120 次/分钟 + 10000/日 / key | 创建时按 Key 覆盖 |

- 所有 429 带 `Retry-After`（按窗口内最老一条请求计算，≤窗口秒数；日配额=到零点秒数）
- **fail-open**：Redis 故障时限流放行并计 `linkforge.ratelimit.failopen{reason=error|null}`（「限流已失效」可见）
- 客户端 IP 默认取 socket 地址、**不信任** `X-Forwarded-For`（可伪造绕限流）；仅可信反代后设 `LINKFORGE_TRUST_XFF=true`。同一客户端经 IPv4/IPv6 各占一个计数桶（`127.0.0.1` 与 `::1` 并存属预期）
- 滑窗键在 `linkforge:rl:sw:` 命名空间，与旧固定窗口 STRING 键不同名，升级残留自然过期互不干扰；每 key 内存上界＝窗口内最大放行数

### 跳转读取路径：五层防护

**先说实话**：为了强一致，跳转**每个请求都要读一次 DB 行**判禁用/过期——Redis 只省 URL 字段，不替 DB 挡流量。以下五层省的是：不存在码的 DB miss、热点码的 Redis 往返、同码并发的重复行读，以及雪崩形态。

**多实例（C2 后的对齐与仍存缺口）**：进程内结构保留 Guava Bloom / Caffeine L1（**没有** RedisBloom/Redis Stack，**没有**分布式 L1），跨实例对齐走 **Redis pub/sub 广播**（`CacheBus`，`LINKFORGE_CACHE_BUS_ENABLED` 可整体关闭）：

- **Bloom put 广播**（`linkforge:bloom:put`，payload `<code>|<origin>`）：创建成功本地 put 后广播，各实例订阅后本地 put（自消息幂等再 put）；订阅先于启动全量装载注册，避免装载窗口丢广播。publish 失败 **fail-open**（log + `linkforge.bloom.publish{result=error}`），创建不受影响——漏广播的他机假阴性持续到其 rebuild/重启
- **Bloom 定时 rebuild**：默认 24h（`LINKFORGE_BLOOM_REBUILD_INTERVAL_MS`，`LINKFORGE_BLOOM_REBUILD_ENABLED` 可关）旁路建新过滤器再原子替换；`selectAllCodes()` **仍装入逻辑删码**——rebuild 的价值是容量/fpp 重置与弥补漏广播，**不是**「从过滤器删除已删码」（经典 Bloom 做不到，码位不可复用）；`POST /api/admin/bloom/rebuild` 手动触发（仅租户 ADMIN JWT；MEMBER/API Key 403；单飞，重叠触发 409；多实例需各自调度或分别打到各实例——本接口只影响命中的那个进程）
- **L1 失效广播**（`linkforge:l1:invalidate`）：update/disable/enable/delete 提交时广播一次（延迟双删不重复广播）；订阅端**只**剔本地 L1，不碰 Redis L2/absent/Bloom；**origin 跳过自己**防抹掉刚写穿的新 URL；publish 失败 fail-open；L1 TTL（默认 10s）仍作兜底
- **仍 per-process**：指标 `linkforge.bloom.*` 与 `linkforge.l1.*` 只计本进程，看板曲线不是集群汇总（Grafana 标题 “this process”）；空值缓存与 Redis L2 是共享的；漏广播窗口（publish 失败/订阅断连）内他机仍可能假阴性或旧 URL，兜底 = 短 TTL + 定时 rebuild

1. **Bloom 防穿透（A9）**：进程内 Guava `BloomFilter<String>` 只存短码。负答（`mightContain == false`）是权威否定 → 直接 404 不碰 Redis/MySQL；误判（fpp 默认 1e-4）只是多一次 DB miss 照常 404。启动 `ApplicationReadyEvent` 全量装载，创建成功即 `put`。禁用/过期/删除语义不变（Bloom 只挡「从未存在」）；已删码仍装进 Bloom（逻辑删除、码位不可复用）。装载失败自动 fail-open（`linkforge.bloom.loadfailed`）。**多实例**：创建即广播 put、订阅先于装载（见上「多实例」段）；漏广播窗口由定时 rebuild + 短 TTL 兜底。
2. **空值缓存（B7）**：只缓存「DB 行读取结果为 null」这一种负答，键 `linkforge:absent:{code}`（哨兵 `"1"`）。**禁用/过期/不可渲染绝不写入**（行还在，启用后须立即生效）；创建成功后 DEL。TTL 60s+30s 抖动；`LINKFORGE_ABSENT_TTL_SECONDS<=0` 关闭。
3. **TTL 抖动（防同批过期雪崩）**：正缓存与空值缓存 TTL 统一 `base + uniform[0, jitter]` 只向上抖——正缓存 `3600+300`、空值 `60+30`；同一批创建的码不再同时失效。
4. **Caffeine L1（B8）**：进程内缓存 URL 字符串（与 Redis L2 同形状，不缓存行），maximum-size 10000、TTL 10s。**命中不跳过 singleflight/DB 行读**，禁用/过期语义零变化。多实例：resolution-changing 写路径广播失效、订阅只剔本地 L1（origin 跳过自己；见上「多实例」段），TTL 仍作兜底。
5. **singleflight 防击穿（A10）**：同一短码的并发行读合并成一次在途读（`ConcurrentHashMap<code, CompletableFuture<行>>`，完成即摘除）。跟车等待超时（默认 500ms）自己读库（fail-open）。写路径提交后 `forget(code)`，写后到达的请求重新领头读新行。**不引入分布式锁**：在「每请求必须读行」前提下，分布式互斥只会把读串行化、拉长尾延迟。

**行级 URL 校验门（B8 护栏）**：行的 `original_url` 不可渲染时一律 410，与缓存命中与否无关——「脏行 + 旧缓存未清」永远不会被旧缓存遮蔽成 302（IT 钉住）。

### 点击统计管道（A7 Transactional Outbox）

**设计**：热路径不直接触碰 RabbitMQ。跳转产生点击后在**同一 DB 事务**内写：① 同步明细 `lf_click_log`（`LINKFORGE_SYNC_CLICK_ENABLED`，默认开）；② Outbox `lf_outbox`（PENDING）。`ClickOutboxRelay`（默认批量 100、2s 轮询）投递到 `linkforge.click.exchange`，成功标 SENT；失败按 2^n 秒退避（上限 60s）重试。

- **投递可靠性**：publish 走 correlated confirm + mandatory returns，broker ack 后才标 SENT；nack/路由不可达/确认超时（5s）一律退避重试；超过 `LINKFORGE_MQ_RELAY_MAX_ATTEMPTS`（默认 30）标 FAILED（指标 `linkforge.outbox.failed`；手工重放：`UPDATE lf_outbox SET status='PENDING', next_attempt_at=NULL WHERE status='FAILED'`）。**SENT 行**由定时清理删除：`linkforge.retention.sent-days` / `LINKFORGE_SENT_RETENTION_DAYS`（默认 **7** 天，`<=0` 关闭）。只删 `status='SENT'` 且 `sent_at` 早于窗口的行，PENDING / FAILED / 在途行不动；任务按批 `LIMIT`，重复执行是空操作。Outbox 的 `sent_at` 用数据库时钟比较。多实例 at-least-once，消费端 eventId 幂等兜底（`lf_consumed_event` 唯一索引 + 按天累加 `lf_click_daily`）；消费失败进死信 `linkforge.click.dlq`
- **关 sync 后明细不丢**：消费者为 UUID 事件回填 `lf_click_log`，明细/UV 最终一致；断 MQ/断 Relay 期间点击停在 outbox（跳转照常 302），恢复自动补投
- **对账**：`ClickLogReconciler`（默认 30s）仅 sync 开启时运行（直连补聚合安全网）；sync 关闭时追平完全由 outbox 承担
- **手工对账**（sync 开时两边应相等）：

```sql
SELECT (SELECT COUNT(*) FROM lf_click_log) AS detail,
       (SELECT IFNULL(SUM(clicks),0) FROM lf_click_daily) AS aggregate;
```

### 维度分析（A8 预聚合）

只做消费路径：`consume` 在既有幂等事务内把 UA / Referer 解析进 `lf_click_dim_daily`，302 热路径零新增计算。

- **设备桶**（bot 优先 → tablet → mobile → desktop → unknown；轻量确定性规则无第三方库）；**来源桶**（Referer 归一化 host，小写、去 `www.`、截断 128；缺失/非法 → direct）
- API：`GET /api/links/{code}/stats/breakdown?dim=device|referer_host|os|browser|variant&days=1..90`（仅链主）；控制台同步展示
- 口径：维度计数是**点击数**，与 UV（按 IP 去重）不同；历史明细不回填
- **一致性口径分层（S/N 波明示）**：breakdown 读的是消费端异步预聚合表（`lf_click_dim_daily`），**最终一致**——刚发生的点击要等 outbox 消费落桶后才计入，短暂落后于明细；与之相对，`stats` 的总量/按天/UV 直读明细并在同一可重复读快照内完成（见上表），单次响应自洽。两条读路径的口径差异是设计，不是 bug

### 非人点击（B2：预取与预览 bot 照常 302 但不计）

**设计**：窄名单，只挡「自报家门」的请求。浏览器/IM 的**预取**（`Sec-Purpose: prefetch` 及 `prefetch;prerender`、旧式 `Purpose`/`X-Purpose`/`X-Moz`）与**具名预览 bot**（Slackbot、facebookexternalhit、Twitterbot、TelegramBot、WhatsApp、Discordbot、Googlebot 等 21 个默认 token）照常得到 302 与相同 `Location`，但**全链路不计**：无明细、无 UV、无聚合、无 Webhook，只计 `linkforge.click.skipped{reason=prefetch|preview_bot}`。

- 判定点在跳转限流**之后**——预览 bot 照样消耗按 IP 的跳转限流
- `curl`/`wget`/`java`/`okhttp`、泛词 `bot` 与 App 内置浏览器（FBAN/Instagram/MicroMessenger，真人）**不在名单、照常计数**；名单外自动化 UA 仍进 `device=bot` 维度桶
- 配置：`LINKFORGE_CLICK_FILTER_ENABLED` / `_PREFETCH_ENABLED` / `_BOT_UA_TOKENS`（逗号分隔**整表覆盖**）
- **诚实边界**：UA 可伪造；浏览器把预取 302 用于真实导航会**少计**；名单外爬虫仍计数；`enabled=false` 恢复旧口径

### 目标域名名单门禁（B9）

**先说边界**：本服务**就是开放重定向**——任何登录用户可缩短任意 http(s) 目标。B9 只是一层**手工维护的本地域名名单** + userinfo 规则：没有接 Google Safe Browsing / PhishTank 或任何信誉服务，不做内容扫描、不做 DNS 解析；名单外的新钓鱼域照样能建能跳；WARN 中间页可被 `?lf_continue=1` 绕过；目标站自己的二次跳转管不到。统一叫「本地域名名单门禁」，不叫「防钓鱼系统」。

- **判定（纯函数 `TargetPolicy.evaluate`）**：host 规范化（去尾点、小写、IDN punycode）后按 **label 边界后缀匹配**（`evil.com` 命中 `a.evil.com`，不命中 `notevil.com`、`evil.com.cn`）；BLOCK 优先于 WARN；**userinfo 规则**（`https://paypal.com@evil.com` 伪装）：建链/改链 → 400，存量行跳转 → WARN 中间页
- **检查时机**：① 建链/改链 BLOCK → 400（消息不回显名单项）；② 跳转时对**行上的 URL** 复查——名单变更对存量链立即生效，零额外 I/O
- **页面**：无 JS、无外链资源、全部动态值 `HtmlUtils.htmlEscape` 转义（有直接单测 `GatePagesTest` 钉住）、CSP `default-src 'none'`。BLOCK → 403 拦截页（无 Location、`no-store`）；WARN → 200 警示页（显示转义后目标与 punycode host，`noindex` + `no-referrer`）
- **名单来源**：`LINKFORGE_PHISHING_BLOCK_DOMAINS` / `_WARN_DOMAINS`（逗号分隔整表覆盖，默认空）+ 可选 `_BLOCKLIST_FILE`（每行一域、`#` 注释、`!warn ` 前缀=警示级）；按 mtime 热加载（默认 30s），坏文件/消失 → 保留旧快照 + `linkforge.phishing.reload{result=failed}`。**无管理 API**
- **恶意域名 feed（批次 3b，可选）**：`LINKFORGE_MALICIOUS_FEED_ENABLED=true` 时定时（默认 6h）拉取 URLhaus hostfile 落库 `lf_malicious_host`，内存快照并入 BLOCK 集（policy 层理由码 `malicious_feed`，wire 层不回显）。边界不变：同步是「名单来源自动化」，判定仍纯本地、**零逐请求外呼信誉服务**，不破 D-Bw345-29；默认关；feed 里消失的 host 不自动解禁；失败保留旧快照 + 新鲜度 gauge（`linkforge.malicious.feed.*`）。**`last_success` 口径（S/N 波，审计 S3）**：指最后一次**成功应用**（快照重建完成）的同步时刻，不是最后一次下载成功——某轮下载与落库都成功、但内存快照重建失败时，该轮计 `linkforge.malicious.feed.sync{result=apply_failed}` 且 `last_success` 不推进，旧快照继续判定
- **与 `WebhookTargetGuard` 分工**：Guard 防**服务端出站请求**（SSRF：DNS 解析后拒私网/元数据 IP）；B9 管**浏览器去访问的目标域**——私网/内网目标照常允许（企业内网短链是合法用法）。互不复用

### 密码短链（B3）

**设计**：建链/改链携带 `accessPassword`（4–64 字符）即受保护。库里只存 **BCrypt 哈希**（`access_password_hash`，V7），哈希与明文**永不出 API/CSV/日志**；清除走显式 `SET NULL`（MyBatis-Plus 默认 NOT_NULL 策略会跳过 null 字段，IT 钉住 DB 列确为 NULL）。

- **受保护 GET**：无有效凭证 → 200 解锁页（页面不出现目标 URL 与 title，`noindex`+`no-store`），**不计点击**；HEAD → 401（探测方知道要凭证）；预览 bot 看到 unlock 页同样不计
- **解锁**：`POST /r/{code}/unlock` 成功 → 303 回 `/r/{code}` + `Set-Cookie lf_ac_{code}`（`Path=/r/{code}`、`HttpOnly`、`SameSite=Lax`、默认 1 小时）；失败 → 401 + 解锁页（不提示剩余次数）
- **cookie 语义**：值 = `{exp}.{HMAC-SHA256 签名}`，绑定 linkId+code+exp+**pwdVer**（当前哈希 SHA-256 前 8 字节）——**改/清密码后旧 cookie 即刻失效**；常量时间比较；跨链不通用；密钥由 `JWT_SECRET` 域分离派生（无新增 env；轮换 JWT_SECRET 会使全部解锁 cookie 失效）
- **爆破防护**：unlock **先两级限流、后 BCrypt**（同 IP 同码 5 次/300s + 同码总量 50 次/300s）——否则 BCrypt 的几十 ms CPU 会被打成 DoS；IT 用「第 6 次提交**正确**密码仍 429」钉住顺序
- **判定顺序（D-Bw345-51）**：B9 BLOCK 403 → 密码门 → B9 WARN → B2 → 302。受保护的恶意链不给解锁页
- **诚实边界**：保护的是「短链入口」不是目标资源——拿到原 URL 的人可直接访问；无 ACL/一次性密码/审计日志；解锁表单无 CSRF token（CSRF 全局已关闭，SameSite=Lax + 表单只能解锁，风险低）

### 物料与投放（C1：QR + UTM）

给已有短链出二维码物料、给目标 URL 拼标准 UTM 参数：

- **QR 图**：`GET /api/links/{code}/qr.png` → `image/png`。鉴权与链接面一致（所有者 JWT / 有权 API Key；TENANT Key 可读本租户），**无鉴权公开 PNG 路由不存在**；参数 `size` 128–1024（默认 256）、`margin` 0–4（默认 1）、`ec` L/M/Q/H（默认 M），非法即 400；响应 `Cache-Control: private, max-age=60`，不落盘不进 Redis
- **码面内容**：永远是 `{public-base-url}/r/{code}`（`LINKFORGE_PUBLIC_BASE_URL`，默认 `http://localhost:8080`）——扫码走完整跳转/解锁/门禁/计数路径；**JWT、API Key、签名一律不进码面**；密码链出 QR 不绕过解锁
- **短时分享链**：所有者 `POST /api/links/{code}/qr-share`（可选 `ttlSeconds`，钳制 1–3600，默认 300）→ `{base}/api/links/{code}/qr.png?exp=&sig=`。`sig = HMAC-SHA256(code|exp)`（密钥 `LINKFORGE_QR_SHARE_SECRET`，留空则由 `JWT_SECRET` 域分离派生，无需配置）；持签请求免登录下图，过期/改签 → 401；分享响应 `private, no-store`。实现：`QrShareAuthFilter` 只在验签通过时授予 `ROLE_QR_SHARE`——**没有 permitAll 路由**
- **UTM 写入（write-time merge）**：建链/改链带 `utmSource/utmMedium/utmCampaign/utmTerm/utmContent`（各 ≤64，字符限 `[A-Za-z0-9._-]`），**合并进 `original_url` 存库**——跳转路径零改动、目标站分析可见；URL 上已有同名参数**不覆盖**；请求体出现其它 `utm*` 或已知投放 id（gclid/fbclid 等 9 个）→ 400；合并后超 2048 列宽 → 400。**本服务统计口径不变**（维度桶不含 utm）
- **依赖**：QR 渲染用 ZXing `core`+`javase`，版本钉死 `3.5.3`（`zxing.version` property，升级需过 CVE 与解码回归）

### A/B 权重分流与批量导入（C3）

**A/B 权重分流**（一码多目标）：同一短码可挂 0..N 条加权 variant，N=0 时行为与旧链逐字一致（跳 `original_url`）。

- **写路径**：创建/更新可选 `variants`（`[{key, url, weight}]`；key `[A-Za-z0-9_-]{1,32}` 同链唯一、区分大小写；weight 1..10000 正整数，按相对权重抽、总和不必为 100；每链 ≤10）。**整表替换语义**（不传=不动、空数组=清空回单目标），校验（数量、key 唯一、URL 走与创建同款 `requireHttpUrl` + 门禁 BLOCK 检查）在**任何写之前**，替换 delete+insert 走 `TransactionTemplate` 原子。`original_url` 仍必填（列表/QR/门禁/详情展示面不变）；详情 JSON 带 `variants`，CSV 导出保持旧 6 列不破脚本。**控制台编辑无损**：控制台保存时以打开时的 variants 快照比对，未改动就不提交 `variants` 字段，真改动也把每条的 `matchRule` 原样带回——在控制台改个标题不会再把动态路由规则整表清空（外部审计 M6）
- **热路径**：抽签点在全部链层门禁（B9 BLOCK → B3 密码 → WARN 放行）通过后、构造 302 前（`VariantPicker` 权重累积抽签，每成功 302 一次索引点查，O(≤10)）；BLOCK/Locked/WARN 路径不查 variants；**门禁/密码/UTM 的评估对象仍是链层 `original_url`**。`unlock` 成功 303 回 `/r/{code}`，抽签发生在解锁后的 GET——密码链解锁后照常分流
- **缓存与多实例**：L1/L2 仍缓存 `original_url` 作加速提示；**有 variants 时最终 `Location` 以抽签为准**。variants 变更（创建带 variants / 更新替换）走既有 `publishL1Invalidate` 广播（C2 链路，订阅只剔本地 L1）
- **统计**：`V10__link_variant.sql` 建 `lf_link_variant`（`uk_link_variant (link_id, variant_key)`，`variant_key` 内联 `utf8mb4_0900_bin` 大小写敏感）+ `lf_click_log.variant` 可空列。点击事件带所抽 key，`consume` 在既有维度之后**仅当 variant 非空**写 `dim_type=variant`（无 variant 不写该维）；`dim=variant` 合法，`dim=geo` 等非法仍 400
- **动态路由（批次 3a）**：variant 可带可选 `matchRule`（JSON：`devices`/`os`/`languages`/`timeWindows`，键内 OR、键间 AND；写入严格校验、非法 400，跳转读时容错降级为通配）。抽签前先按请求特征（UA 分类的设备/os——与统计分桶同一份实现、Accept-Language 主标签、规则时区下的当前时刻）收窄候选集，无一命中则回退全体抽签，规则只收窄、永不指空。Geo 维度仍不做。**跨午夜时间窗的星期归属（S/N 波，审计 S4-4）**：`timeWindows` 中 `from > to` 的跨午夜窗（如周一 23:00 → 次日 02:00），午夜后的尾段按**开窗日**（起始那天）的星期判定——周二凌晨 01:00 落在「周一开窗」的窗内，而不是按周二判定；非跨午夜窗仍按当日星期
- **分布拟合诊断（批次 3b）**：`GET /api/links/{code}/stats/ab-report` 把 variant 观测分布与配置权重做卡方拟合优度检验（期望、份额 + Wilson 95% CI、p 值手写实现）。先说清定义：本服务只观测点击本身、点击数由抽签决定、没有转化事件——这个报告抓的是**抽签管线失真**（picker 偏差、缓存把某 variant 钉死、路由规则吃掉流量），不是「哪个版本转化更好」；数据不足（总量 <30 或期望 <5）返回 `INSUFFICIENT_DATA` 不硬算；已删 variant 的历史桶单列（orphaned），不进拟合
- **适用性门（S/N 波，审计 S1）**：拟合成立的前提是「窗口内流量只由当前权重抽签产生」。不满足时报告返回 `verdict=NOT_APPLICABLE` 并在 `reason` 字段给理由码，不再对失真分布硬算 CONSISTENT/SKEWED：任一 variant 带实质 `matchRule`（条件路由，流量按请求特征收窄、与权重不可比）→ `CONDITIONAL_ROUTING`；存在孤儿桶或当前变体集的安装时刻落在报告窗口内且晚于链接出生（配置在窗口内被整表替换过，桶里混着旧配置的流量）→ `CONFIG_CHANGED_IN_WINDOW`（孤儿桶的存在本身即构成该证据）；变体集生于窗口内但无法证明先于窗口 → `CONFIG_HISTORY_UNKNOWN`；变体不足两条 → `TOO_FEW_VARIANTS`。配置稳定（变体集安装时刻早于窗口起点）的链接口径不变，照常给拟合结论
- **诚实边界**：按权重随机抽签 + 上述规则收窄；**非 Geo 定向**（明确不做），无转化跟踪、无实验分组框架

**批量 CSV 导入**：`POST /api/links/import`（multipart 字段 `file`，鉴权同 `/api/links/**`）。

- **同步处理一次返回**，面向 ≤100 行量级；**非异步任务/队列/进度查询**（诚实边界）
- **解析**：自写 `CsvImportParser`，零新依赖（RFC4180 风格：引号、双引号转义、引号内逗号/换行、CRLF/LF/lone CR、BOM；全空行跳过）。表头最小必填列 `original_url`，可选 `title`/`custom_code`/`expire_at`/`access_password`/`utm_*`（小写蛇形，未知列忽略）
- **结构性拒绝在任何写之前 400**：>256 KiB、空文件、缺 `original_url` 列、>100 数据行、未闭合引号；超出 `spring.servlet.multipart` 上限同样 400（`MaxUploadSizeExceededException` 专用 handler，不走 500 兜底）
- **部分成功**：逐行走与单链创建**同一路径**（`doCreate`——幂等 settle、Bloom put、广播、absent 清除、缓存写穿全部复用，防校验漂移），行级失败记 `{row, reason}`，**row=文件行号**（表头=1，首个数据行=2），成功行保留；响应 `{successCount, failureCount, successes:[{row,code}], failures:[{row,reason}]}`；失败 reason 固定短串，**密码列值永不回显**
- **限流与幂等**：专用滑窗 `import:user:{userId}`（默认 5 次/60s，`LINKFORGE_IMPORT_RATE_MAX`/`_WINDOW_SECONDS`）整次请求计一次，**不占 create 配额**（100 行不会在创建滑窗第 31 行被 429）；批次 3b 起支持 `Idempotency-Key`（推翻 C3 时「刻意不认」的决定，运营者指令）：首次结果摘要 + 文件字节指纹存 Redis 24h，同 key 同文件重放逐字返回且不重复建链、不占导入限流，同 key 异文件 409

### 开放能力（B4 API Key + B5 Webhook）

#### B4 API Key（哈希存储 + 配额）

外部系统不拿 JWT、改用 API Key 调链接面 API：

- 明文 `lfk_{8位前缀}_{32位Base62}` 只在**创建响应里出现一次**；库里只有 `key_hash = SHA-256(明文)`（唯一索引点查）+ 展示用 `key_prefix`
- 请求头 `X-API-Key: lfk_...`（不能放 `Authorization: Bearer`——混发两样返回 400）；Key 以**创建者用户**身份调用（`ROLE_API_KEY`），租户隔离/限流/幂等语义与 JWT 一致
- **scope（C1）**：`USER`（默认）| `TENANT`。TENANT Key 仍以创建者身份**写**（建链 `created_by` = Key 创建者），但**读/改/删/导出/统计按同租户可见**——一把钥匙操作租户内所有人的链接；跨租户仍 404；USER Key 与 JWT 的归属判定一字未变。**TENANT Key 仅租户 ADMIN 的 JWT 可签发**（`lf_user.tenant_role`，注册创办人即 ADMIN，bootstrap 用户 ADMIN；MEMBER 尝试 → 403）。两种 scope 都**不可调** `/api/keys/**`、`/api/webhooks/**`（403 不变）；列表/详情暴露 `scope` / `createdBy` / `lastUsedAt`
- **权限白名单**：可调 `/api/links/**`（含 stats/breakdown/clicks/export/qr）；不可调 `/api/keys/**`、`/api/webhooks/**`、`/actuator/**` → 403（防泄露后横向扩权）
- **吊销即时**：每请求按 hash 点查一次库，删除后下一请求即 401（不做认证缓存）
- **配额**：分钟滑窗 + 日固定窗两道闸（见[限流体系](#限流体系b6滑动窗口)），超限 429 + `Retry-After`；默认 120/分钟、10000/日，创建时可覆盖；每用户活跃上限 10
- 管理 API（仅 JWT）：`POST /api/keys` / `GET /api/keys` / `DELETE /api/keys/{id}`

下面是 bash。PowerShell 把 `curl` 写成 `curl.exe`，`$JWT` 换成你的 token。

```bash
curl -X POST -H "Authorization: Bearer $JWT" -H "Content-Type: application/json" \
  -d '{"name":"ci","quotaPerMinute":60}' http://localhost:8080/api/keys
# data.key = "lfk_xxxxxxxx_..." （仅此一次）
curl -X POST -H "X-API-Key: lfk_xxxxxxxx_xxx" -H "Content-Type: application/json" \
  -d '{"originalUrl":"https://example.com"}' http://localhost:8080/api/links
```

#### B5 点击 Webhook（建在 Outbox 链上）

租户可配置一个回调地址，点击事件逐次推送（`link.clicked`）：

- **投递来源**：`recordClick` 热路径零新增——点击照旧 outbox → MQ → consume，在幂等去重事务内落 `lf_webhook_delivery(PENDING)`，独立 relay 轮询 HTTP 投递；断 MQ 期间点击停在 outbox，恢复后自动补出投递
- **签名与防重放**：`X-LinkForge-Event-Id`（跨重试稳定）/ `X-LinkForge-Timestamp`（Unix 秒）/ `X-LinkForge-Signature: v1=HMAC-SHA256(secret, ts + "." + rawBody)`；接收方常量时间比较 + **±300s** 容差 + 按 event id 去重
- **payload 最小化**：`{id, type, createdAt, data:{linkId, code, clickedAt, device, refererHost}}`——不推原始 IP / 完整 UA / 完整 Referer
- **secret at-rest**：AES-256-GCM 密文（`v1:` + Base64(nonce‖ct‖tag)），主密钥 env `LINKFORGE_WEBHOOK_SECRET_KEY`（Base64 的 32 字节）。bash 用 `openssl rand -base64 32`。PowerShell 用 `[Convert]::ToBase64String((1..32 | ForEach-Object { Get-Random -Maximum 256 }))`。明文只在创建或轮换时返回一次，GET 只给掩码。**主密钥缺失时 endpoint 管理 503，投递意图照常落 PENDING**（不静默丢），补密钥重启后补投；主密钥丢失须对全部租户 rotate-secret 重发
- **重试**：2xx = SENT；网络错/超时/408/429/5xx 按 `min(1h, 10s·2^attempts)` 退避（首次重试等 20s）；其它 4xx 首败即 FAILED；上限 8 次。退避在 **DB 时钟**上调度，JVM 与 MySQL 时区不一致不会拉长或杀掉退避。SENT 投递行与 Outbox 共用 `LINKFORGE_SENT_RETENTION_DAYS`（默认 7）；webhook 的 `sent_at` 是 JVM 时钟写入的，清理也按 JVM 时钟比较，避免再引入时区错配。PENDING / FAILED 不删
- **SSRF 防护（C4 钉死 rebinding）**：保存时与每次发送前双校验——仅 http/https、拒 userinfo、解析出的所有 IP 拒环回/私网/链路本地（含 169.254.169.254）/CGNAT/ULA、不跟随重定向。**DNS rebinding TOCTOU 已钉死**：投递时**一次解析 → 对全部解析地址校验 → 只向已校验地址建连**（httpclient5 + 自定义 DnsResolver，Host/TLS SNI/证书校验保原 hostname），校验与连接之间不再有第二次解析窗口。**诚实限制**：无端口白名单、无出口代理隔离（仍后置）；`LINKFORGE_WEBHOOK_ALLOW_PRIVATE_TARGETS` 仅测试用
- **调度隔离**：`spring.task.scheduling.pool.size` 默认 6（`LINKFORGE_SCHEDULING_POOL_SIZE`），webhook relay 慢不拖点击 outbox 追平；纯 sync 模式（`LINKFORGE_ASYNC_CLICK_ENABLED=false`）不产生回调
- **聚合模式（C1，`deliveryMode`）**：`PER_CLICK`（默认，逐次推送，行为与上完全一致）| `AGGREGATE`——点击进 `lf_webhook_agg_buffer` 的（endpoint， 窗口， 链接）桶，**双触发**封窗冲刷：窗口到期（默认 60s，可配 15–300）或窗内累计点击达 `aggregateMaxEvents`（默认 100）；冲刷为**单事务 drain**：锁定缓冲行 → 落 `lf_webhook_delivery`（`event_type=link.clicks.digest`，`event_id=digest-{endpointId}-{windowStart}-{seq}`，`seq` 为每 endpoint 单调递增的冲刷序号，存 `lf_webhook_flush_state`，V15）→ 只删已锁定的行，同事务提交；同桶在冲刷窗口内的新增点击落入下一窗、迟到桶也不会再因 event_id 撞车被吞（外部审计 M3），**签名/SSRF/重试/relay 全部复用逐次链路**。每 digest 最多 500 个 link 桶，超出同窗开 `-partN` 续篇（不静默丢；配置硬上限超出才置 `truncated:true`）；已封窗的迟到点击并入下一开放窗并带 `late:true`，不回补历史。**投递语义 at-least-once**——接收方按 `X-LinkForge-Event-Id` 去重；digest payload 同样无原始 IP/完整 UA、每 link 至多 1 条 sample。切换模式不换 secret；AGGREGATE→PER_CLICK 先冲刷缓冲；删除带缓冲的 endpoint 时缓冲以 **FAILED digest 行留痕**（不静默丢，不发送）

### 可观测（B1 Prometheus + Grafana）

- **抓取端点**：`/actuator/prometheus` 由专用令牌守卫——`Authorization: Bearer {LINKFORGE_METRICS_SCRAPE_TOKEN}` 常量时间比较；**令牌未配置 = 对所有请求 401（fail-closed）**；API Key 打它 403；令牌不进仓库（`.env` 与 `ops/observability/scrape-token` 各一份，后者 gitignore；Prometheus 原生 `authorization.credentials_file`；**文件须对容器内进程可读，见「常见坑」**）
- **一键起观测栈**：`docker compose --profile observability up -d`（默认 up 不含）。镜像 tag 写死（prom/prometheus:v2.55.1、grafana/grafana-oss:11.3.0），端口只绑 127.0.0.1。Prometheus 是 9090，Grafana 宿主机端口是 3001（容器内仍是 3000，避开本机已被占用的 3000）；Grafana 密码 `GRAFANA_ADMIN_PASSWORD`（默认值仅限本机）；看板「LinkForge SLO」自动 provision（datasource uid `linkforge-prom`），截图见 `docs/img/grafana-*.png`
- **看板**：跳转 QPS/状态、P50/P95/P99（直方图）、SLO 达标率（≤100ms）与 5xx 率、跳过与限流拒绝、L1（本进程）/ L2（Redis）命中、Bloom（本进程）/ absent、singleflight、fail-open、Outbox/Webhook 积压、API Key、门禁与解锁、JVM/Hikari。L1 与 Bloom 面板不是集群命中率。**SLO 阈值是 Demo 目标不是生产承诺**；`DashboardMetricsIT` 断言看板引用的每个指标都真实存在于 scrape
- **tag 有界**：任何 tag 不含 code/URL/域名/IP/用户/Key id，`uri` 只出现模板值（`/r/{code}`）；`http.server.requests` 开 percentile 直方图 + SLO 桶（仅该 meter）；积压 gauge（`BacklogGauges` 每 15s 采样，不在 scrape 线程查库，失败保留上次值）
- **关联与错误日志（S/N 波，审计 N1）**：每个响应带 `X-Correlation-Id` 响应头（服务端生成、不采信入站值），服务端日志行以 `[%X{cid}]` 标注同一 id，一次请求的前后端证据可按 id 对齐；5xx 或带 cause 的 `BizException` 由全局异常处理器在服务端**恰好记一次** error（含堆栈与 cause 链），wire 仍只回固定文案——如 Bloom 手动重建失败只回 `bloom rebuild failed`，底层 SQL/连接细节只进服务端日志、不进响应体

### 数据迁移（Flyway，V1–V15）

schema 版本化在 `src/main/resources/db/migration`，应用启动自动迁移（`baseline-on-migrate=true`）：

- **全新数据卷**：首次启动自动建全部表（Compose 的 MySQL 不挂 initdb 脚本）
- **已到 v1.0.0 schema 的存量卷**（表齐、无 `flyway_schema_history`）：自动记 baseline（version 1）跳过 V1，无需删卷，幂等可重复跑；`scripts/migrate.sh` 可对存量库单独驱动
- **更老的卷**（缺 `lf_click_daily`/`lf_consumed_event`）：先按 `db/schema.sql` 里的 `CREATE TABLE IF NOT EXISTS` 补表（幂等）再启动

`db/schema.sql` 仅作历史参考，不再被执行；新增 DDL 一律写 `db/migration` 新版本（V7 = `access_password_hash`；V8 = API Key `scope` + 用户 `tenant_role`；V9 = webhook 聚合三列 + `lf_webhook_agg_buffer`；V10 = `lf_link_variant` + `lf_click_log.variant` 列；V11 = 用户 `token_version` / `must_change_password` + `lf_refresh_token`；V12 = `lf_tenant_invitation` + 存量空角色回填 MEMBER；V13 = 链接 `tags` 列 + variant `match_rule` 列；V14 = `lf_malicious_host`；V15 = `lf_webhook_flush_state` 聚合冲刷序号）。

## ⚙️ 配置参考

口令与 `JWT_SECRET` 只有环境变量，无 yml/代码默认值；本地示例见 `.env.example`。以下按域分组（默认值括注）。

**必填（缺失起不来）**

| 变量 | 说明 |
|------|------|
| `LINKFORGE_BOOTSTRAP_PASSWORD` | bootstrap 用户口令 |
| `SPRING_DATASOURCE_PASSWORD` / `SPRING_RABBITMQ_PASSWORD` | MySQL / RabbitMQ 口令 |
| `JWT_SECRET` | JWT HMAC 密钥 ≥32 字符（也用于解锁 cookie 域分离派生） |

**认证与令牌**

| 变量 | 默认 |
|------|------|
| `JWT_EXPIRE_HOURS` | 1（access token 有效期） |
| `LINKFORGE_REFRESH_EXPIRE_DAYS` | 30（refresh token 每行有效期，轮换滑动续期） |
| `LINKFORGE_INVITATION_EXPIRE_DAYS` | 7（邀请有效期） |

**限流与网络**

| 变量 | 默认 |
|------|------|
| `LINKFORGE_REGISTER_MAX` / `_WINDOW_SECONDS` | 5 / 600 |
| `LINKFORGE_LOGIN_RATE_MAX` / `_WINDOW_SECONDS`、`LINKFORGE_LOGIN_ACCOUNT_RATE_MAX` / `_WINDOW_SECONDS` | 5 / 600（IP 桶与账号桶，双桶任一满即拒） |
| `LINKFORGE_REFRESH_RATE_MAX` / `_WINDOW_SECONDS` | 5 / 600 |
| `LINKFORGE_LOGOUT_RATE_MAX` / `_WINDOW_SECONDS` | 5 / 600 |
| `LINKFORGE_ACCEPT_INVITATION_RATE_MAX` / `_WINDOW_SECONDS` | 5 / 600 |
| `LINKFORGE_CREATE_RATE_MAX` / `_WINDOW_SECONDS` | 30 / 60 |
| `LINKFORGE_IMPORT_RATE_MAX` / `_WINDOW_SECONDS` | 5 / 60（整次 import 计一次，不占 create 配额） |
| `spring.servlet.multipart.max-file-size` / `max-request-size` | 256KB / 512KB（仅导入端点接收上传；超出 → 400） |
| `LINKFORGE_REDIRECT_RATE_MAX` / `_WINDOW_SECONDS` | 300 / 60 |
| `LINKFORGE_TRUST_XFF` | false（仅可信反代后开） |

**跳转读取路径**

| 变量 | 默认 |
|------|------|
| `LINKFORGE_BLOOM_ENABLED` / `_EXPECTED_INSERTIONS` / `_FPP` | true / 100000 / 0.0001 |
| `LINKFORGE_BLOOM_REBUILD_ENABLED` / `_REBUILD_INTERVAL_MS` | true / 86400000（C2 定时 rebuild；`POST /api/admin/bloom/rebuild` 手动） |
| `LINKFORGE_CACHE_BUS_ENABLED` | true（C2 Bloom put / L1 invalidate 广播总线；false = 不订阅不发布） |
| `LINKFORGE_SINGLEFLIGHT_ENABLED` / `_WAIT_TIMEOUT_MS` | true / 500 |
| `LINKFORGE_CACHE_TTL_JITTER_SECONDS` | 300 |
| `LINKFORGE_ABSENT_TTL_SECONDS` / `_JITTER_SECONDS` | 60 / 30（≤0 关闭空值缓存） |
| `LINKFORGE_L1_ENABLED` / `_MAXIMUM_SIZE` / `_TTL_SECONDS` | true / 10000 / 10 |

**点击与门禁**

| 变量 | 默认 |
|------|------|
| `LINKFORGE_SYNC_CLICK_ENABLED` / `LINKFORGE_ASYNC_CLICK_ENABLED` | true / true |
| `LINKFORGE_MQ_RELAY_ENABLED` / `_BATCH_SIZE` / `_FIXED_DELAY_MS` / `_INITIAL_DELAY_MS` / `_MAX_ATTEMPTS` | true / 100 / 2000 / 3000 / 30 |
| `LINKFORGE_MQ_RECONCILE_FIXED_DELAY_MS` | 30000（仅 sync 开时运行） |
| `LINKFORGE_CLICK_FILTER_ENABLED` / `_PREFETCH_ENABLED` / `_BOT_UA_TOKENS` | true / true / 21 个具名预览 bot（整表覆盖） |
| `LINKFORGE_PHISHING_ENABLED` / `_BLOCK_DOMAINS` / `_WARN_DOMAINS` / `_BLOCKLIST_FILE` / `_RELOAD_INTERVAL`（毫秒） / `_REJECT_USERINFO` | true / 空 / 空 / 空 / 30000 / true |
| `LINKFORGE_MALICIOUS_FEED_ENABLED` / `_URL` / `_INTERVAL_MS` | false / URLhaus hostfile / 21600000（6h） |
| `LINKFORGE_CLICKS_EXPORT_MAX_ROWS` | 100000（原始点击导出行数上限） |

**密码短链 / API Key / Webhook / 可观测**

| 变量 | 默认 |
|------|------|
| `LINKFORGE_LINK_ACCESS_TTL_SECONDS` / `_UNLOCK_IP_MAX` / `_UNLOCK_CODE_MAX` / `_UNLOCK_WINDOW_SECONDS` | 3600 / 5 / 50 / 300 |
| `LINKFORGE_APIKEY_QUOTA_PER_MINUTE` / `_PER_DAY` / `_MAX_ACTIVE` | 120 / 10000 / 10 |
| `LINKFORGE_WEBHOOK_ENABLED` / `_SECRET_KEY` / `_RELAY_FIXED_DELAY_MS` / `_MAX_ATTEMPTS` / `_ALLOW_PRIVATE_TARGETS` | true / env 必填 32 字节 / 2000 / 8 / false（仅测试） |
| `LINKFORGE_WEBHOOK_AGGREGATE_MAX_PARTS` / `_AGGREGATE_SWEEP_FIXED_DELAY_MS` / `_AGGREGATE_SWEEP_INITIAL_DELAY_MS` | 10 / 5000 / 3000（C1 聚合 digest：part 硬上限与扫窗节奏；窗口/阈值按租户在 endpoint 上配置） |
| `LINKFORGE_PUBLIC_BASE_URL` | http://localhost:8080（QR 码面与分享链的对外 origin） |
| `LINKFORGE_QR_SHARE_SECRET` | 空（=由 `JWT_SECRET` 域分离派生分享签名密钥） |
| `LINKFORGE_IDEMPOTENCY_TTL_SECONDS` | 86400 |
| `LINKFORGE_METRICS_SCRAPE_TOKEN` / `LINKFORGE_METRICS_BACKLOG_INTERVAL` | 空（=端点 fail-closed 401）/ 15000 |
| `LINKFORGE_SENT_RETENTION_DAYS` | 7（SENT 的 outbox / webhook 投递行保留天数；`<=0` 关闭清理。可选：`LINKFORGE_SENT_CLEANUP_INTERVAL_MS` 默认 3600000、`_INITIAL_DELAY_MS` 默认 60000、`_BATCH_SIZE` 默认 1000、`_MAX_PASSES` 默认 10） |

**连接与其他**：`SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATA_REDIS_HOST/PORT/PASSWORD`、`SPRING_RABBITMQ_HOST/PORT/USERNAME`、`LINKFORGE_BOOTSTRAP_TENANT`（demo）、`LINKFORGE_BOOTSTRAP_USERNAME`（admin）、`GRAFANA_ADMIN_PASSWORD`。**公网部署**：设 `SPRING_PROFILES_ACTIVE=prod` 一键收紧（health 细节 `when_authorized`、springdoc 与控制台关闭、对应路径 denyAll）。

纯 `prod` 启动变量、发行包冒烟与 V15 变体桶修复步骤见[首批验收记录](docs/source-learning/2027-spring-review/batch-1-evidence.md)。

## 📊 指标参考

`/actuator/metrics/**`（JWT）与 `/actuator/prometheus`（抓取令牌）。公共 tag `application="linkforge"`。

| 域 | 指标 |
|------|------|
| 跳转/点击 | `linkforge.links.created`、`linkforge.redirects`、`linkforge.click.skipped{reason=prefetch\|preview_bot}`、`linkforge.click.record.failopen`（C5 记账 fail-open） |
| 限流 | `linkforge.ratelimit.rejected{entry=register\|create\|redirect}`、`linkforge.ratelimit.failopen{reason=error\|null}` |
| Bloom | `linkforge.bloom.rejected` / `.loaded` / `.loadfailed`、`.publish{result=ok\|error}` / `.subscribe.put` / `.rebuild{result=ok\|busy\|error}`（C2 广播与 rebuild） |
| singleflight | `linkforge.singleflight.loads` / `.shared` / `.timeout` |
| 缓存 | `linkforge.cache.absent.hit` / `.put`、`linkforge.l1.hit` / `.miss`、`linkforge.cache.l2{result=hit\|miss}`、`linkforge.l1.invalidate.publish{result=ok\|error}` / `.remote`（C2 失效广播）、`linkforge.cache.failopen{op=l2_get\|l2_set\|l2_delete\|idem_get\|idem_acquire\|idem_settle\|absent_mark\|absent_clear}`（C4 L2/幂等 + C5 absent fail-open） |
| 门禁 | `linkforge.phishing.gate{action,stage}`、`.continue`、`.reload{result}`、gauge `.rules{level}` |
| 密码短链 | `linkforge.link.unlock{result=ok\|bad_password\|rate_limited}`、`linkforge.link.locked` |
| API Key | `linkforge.apikey.auth{result=ok\|invalid\|revoked\|ambiguous}`、`.quota.rejected{window}` |
| Webhook | `linkforge.webhook.delivery{result}`、`.enqueued`、`.blocked`、`.enqueue.failed{reason}`、`.relay.skipped{reason}`、`.aggregate.flush{result=ok\|partial\|error}`（C1 聚合冲刷） |
| Outbox | `linkforge.outbox.sent`、`.failed`、gauge `.pending`；gauge `linkforge.webhook.pending` / `.failed` |
| HTTP/JVM | `http.server.requests`（percentile 直方图 + SLO 桶）、Hikari、JVM（Boot 自带） |

## 🧪 测试与质量

- **508 例**（tag v2.0.0 时 211 → 抛光 220 → C1 261 → C2 +20 → C3 +26 → C4 +8 → C5 +4 → 批次 1 +16 → 批次 2a +18 → 批次 2b +13 → 批次 3a +34 → 批次 3b +40 → 外部审计修复波 +32 → S/N 波 +36）：surefire 纯单测 **226** + failsafe Testcontainers 集成 **280** + 时区 fork **2**（`WebhookRetryClockIT` 独立 fork 到 Asia/Shanghai，钉 DB 时钟退避）。静态徽章会随例数变化，以本行拆分为准
- **红先纪律**：每个特性先提交测试（CI 红 = 证据）再提交实现（CI 绿）；B 波 3+4+5 轮 13 次分支红全部留档根因（progress.md）
- **CI**：GitHub Actions `mvn -B verify`（ubuntu + 原生 Docker Testcontainers），push 即跑，main 恒绿
- **连接预算口径**：集成测试共享一个 Testcontainers MySQL（`--max-connections=500` 是**配置侧天花板**）；上下文峰值 ≈ 27×10+15×4 = **330 是最坏情形推导值**（每上下文 Hikari 同时满池的纸面相加；42 个 *IT、15 个显式 4，其中 C1/C2/C3/C4 新增各 3/4/2/1 个均 4，C5 零新 IT；时区 fork 独立 JVM 另计），余量 170，全绿即零 `Too many connections`。三个 relay-enabled webhook IT 钉 `@DirtiesContext(AFTER_CLASS)`，类结束即关上下文，实际峰值低于纸面。（注：330 是 C5 时点的推导；批次 1–3 累计新增 25 个 *IT 类（现共 67 个）后纸面峰值待重算，「全绿即零 `Too many connections`」的实测结论不变）
- **对账与故障演练**：`scripts/mq-drill.sh` / `scripts/outbox-drill.sh` 断 MQ 追平；`scripts/fault-drill.sh`（C4）redis 停服 / webhook 5xx / mysql 只读三段，本机实测 `FAULT DRILL OK`（C5 于 tip `e0c567c` 复验，2026-11-01：只读态 GET /r 仍 302——点击记账 fail-open，HEAD 保留次要；PASS 行原文见 [docs/progress.md](docs/progress.md) C5 章 Compose 手验证据），回归皆绿
- 审计证据与逐轮记录：[docs/progress.md](docs/progress.md)。P0–FE 各章是历史快照；文末索引和 v3.0.0 冻结章对应当前口径

## 📈 性能与压测

见 [docs/bench.md](docs/bench.md)。下面是 **Windows 历史数字**（`df904f8`，2026-10-24，Docker Desktop/WSL2，固定窗口限流时期，早于 A7–B8、B6 滑窗，也早于 3.0.0），**不是本版成绩**：health 基线 888 QPS；跳转写路径分解：关同步明细后 13→276 QPS、P50 678→31ms；缓存命中率 100%。**B10 Linux bench 仍未跑**，3.0.0 不补任何新数字。密码门、域名名单和滑窗 ZSET 都在热路径上，本版吞吐没有新的实测。

## 🗺️ 待办与后续

2027 春招打磨已选定 4–6 周开发周期。任务优先级、依赖和验收以[开发任务书](docs/source-learning/2027-spring-review/development-plan.md)为准，问题证据见[三轮调研定稿](docs/source-learning/2027-spring-review/decision-report.md)。下表记录其余待办，详见[历史 Backlog](docs/backlog.md)。

| 状态 | 事项 |
|------|------|
| 已排期 | B10 Linux 基线与复测，见任务书 T01、T13 |
| 登记，不排期 | Geo、短码防枚举、实时点击流、UTM 构建器、Bot 过滤扩展 |
| 登记，不排期 | 成员管理控制台；feed 条数/字节上限与流式落库；创建幂等 owner CAS；API Key retention；端口白名单 / 出口代理 |
| 明确砍掉 | 独立 SPA；恶意 feed 的逐跳重定向校验；熔断框架 |
| 上云再议 | 自定义域名、多实例指标聚合（当前没有云部署） |

表中其余登记项保留到后续选题。

## 📜 版本历史

| 版本 | 日期 | 内容 |
|------|------|------|
| **v3.0.0** | 2026-11-08 | 功能冻结。pom 升到 3.0.0（OpenAPI 随 build-info）。产品祖先 `3f545cc`：Muse 批次 1–3 与修复波、S/N 波都已在这条线上。独立复审 **PASS_WITH_NITS**，508/508，Gate M1–M8 通过。接受的披露：浏览器未手点；导入崩溃不宣称恰好一次；`DimBreakdownIT` 历史 flaky。延期项只登记。无新迁移（V1–V15），无新功能。C5 那次冻结后来按指令解冻过；这一版是重新冻结 |
| **解冻批次 1–2（含于 v3.0.0）** | 2026-11-07 | C5 冻结后经运营者指令解冻：批次 1 审计修复（登录双桶限流 + 失败时序恒定、stats 口径统一、Webhook 冲刷快照删除、Outbox 状态守卫、update 单事务、BizException 拆 httpStatus/code）→ 批次 2a 认证地基（access 1h + refresh 轮换/重用检测、token_version、过滤器状态复查、强制改密；V11）→ 批次 2b 团队协作（邀请、成员管理、最后 ADMIN 护栏、管理员重置；V12）；测试 319→366；两批各带收尾文档对账 |
| **解冻批次 3（含于 v3.0.0）** | 2026-11-08 | P1 主体：3a 链接标签/关键词检索 + variant 动态路由（设备/语言/时间窗规则收窄抽签；V13）→ 3b 原始点击导出（10 万行上限）、A/B 分布拟合诊断、幂等深化（请求指纹 409、重放不烧限流、导入支持 Idempotency-Key）、URLhaus 恶意域名 feed 同步（默认关；V14）；测试 366→440；收尾文档对账随批完成 |
| **外部审计修复波（含于 v3.0.0）** | 2026-11-08 | 批次 1–3 交付经外部审计（Grok）复审判 FAIL/MUST_FIX，8 项必修以三 PR 全数修复并合入：PR-A 会话撤销原子化（refresh/logout-all 同锁串行、token_version 原子自增）+ 最后 ADMIN 护栏改锁内当前读 + 管理员重置连带永久撤销 API Key 且改密墙覆盖被撤 Key（M1/M2/M7）；PR-B 聚合冲刷改单事务 drain + 单调 flush_seq（V15）、幂等指纹纳入密码 HMAC、CSV 导入 owner lease 互斥（M3/M4/M5）；PR-C 控制台编辑无损保存 matchRule、CSV 导出公式中和（M6/M8）；并发合同测试以屏障交错钉住竞态。测试 440→472。当时列出的 Should-fix 已由下一行的 S/N 波交付或改为登记，不再是待办队列 |
| **S/N 波（含于 v3.0.0）** | 2026-11-08 | 审计 Should-fix 的瘦身一波（两 PR 合入）：PR-α（#25）S1 A/B 报告适用性门（条件路由/窗口内配置变更/配置史不可证时返回 NOT_APPLICABLE + 理由码，不再对失真分布硬给拟合结论）、S4-4 跨午夜时间窗改开窗日星期归属、S4-1 stats 总量/按天/UV 改同一可重复读快照、N1 异常日志卫生（带 cause 的 BizException 服务端恰记一次 + X-Correlation-Id 贯穿）、S4-5 认证存储故障时双过滤器回稳定 503、S3 feed `last_success` 改「最后成功应用」口径；PR-γ（#24）S2 控制台闭环小件组（强制改密页、邀请接受、`prompt()` 移除改 modal、启动会话恢复、导入 refresh 重试、logout-all 按钮、列表关键词/标签筛选）。测试 472→508（226+280+2），无新迁移（V15 仍最新）。成员管理 UI、feed 上限、创建租约 CAS、Key retention 改为登记、不排期。独立复审随后判 PASS_WITH_NITS，随 v3.0.0 冻结 |
| **C5（含于 v3.0.0）** | 2026-11-01 | 收口 C5：点击记账 fail-open（`resolveForGet` 调用点 catch `DataAccessException`、meter `linkforge.click.record.failopen`——主链路 302 不依赖 Redis/点击写/Webhook 任一侧写成功）+ C4 nit 收尾（main tip 记账行、absent fail-open meter、Compose 手验证据入档 progress）+ fault-drill mysql-ro 主探针改 GET 302 + 面试 Demo 五步（README）；测试 315→319。当时宣布过一次功能冻结，随后按运营者指令解冻；现行冻结是 v3.0.0 |
| **C4（含于 v3.0.0）** | 2026-11-01 | 深化 C4：Webhook SSRF DNS rebinding 钉死（httpclient5 + 自定义 DnsResolver——投递时一次解析、全 IP 校验、只连已校验地址，Host/SNI 保原 hostname）+ 故障演练 `scripts/fault-drill.sh`（redis 停服 / webhook 5xx / mysql 只读，SKIP 语义）+ Redis L2/幂等 fail-open（`linkforge.cache.failopen`）+ C3 审计修复并入（S1 建链+variants 同事务 / N2 update 带 variants / N3 delete 清 variants）；测试 307→315；红先三块 CI 留档（conclusion 列） |
| **C3（含于 v3.0.0）** | 2026-10-31 | 深化 C3：A/B 权重分流（一码多目标 ≤10 按权重抽签、密码/门禁/UTM 仍链层、`dim=variant` 统计分桶）+ 批量 CSV 导入（同步 multipart ≤100 行、部分失败返回文件行号+原因、专用 import 限流）；V10 迁移；测试 281→307；红先两块 CI 留档（conclusion 列） |
| **C2（含于 v3.0.0）** | 2026-10-31 | 深化 C2：Bloom put 广播 + 定时 rebuild（24h + ADMIN 手动、单飞、旁路原子替换）+ L1 失效广播（origin 跳过、只剔 L1）；维度 os/browser（轻量 UA 规则，Geo 不做）；C1 审计 N1/N4 docs；测试 261→281；红先四轮 CI 留档（conclusion 列） |
| **C1（含于 v3.0.0）** | 2026-10-31 | 深化 C1：QR 物料 + 短时签名分享链（ZXing 3.5.3）+ UTM 写时合并；API Key 双 scope（TENANT 仅租户 ADMIN 签发，租户级可见性）；Webhook 聚合推送（双触发 digest、at-least-once、part 续篇、late 标记）；V8/V9 迁移；测试 220→261；红先三轮 CI 留档 |
| **v2.0.0** | 2026-10-25 | 深化 A2–A10（保留字/HEAD 探测/Flyway/Outbox/维度/Bloom/singleflight）+ B 档波 1–5：B7 空值缓存+TTL 抖动、B8 L1、B4 API Key、B5 Webhook、B6 滑动窗口限流、B2 非人点击不计、B9 域名名单门禁、B3 密码短链、B1 Prometheus+Grafana；测试 155→211；多轮审计（含两次修复轮）通过；tag `v2.0.0` |
| v1.0.0 | 2026-10-24 | P0–P5 完整交付：Compose 三件套、认证、短链 CRUD、缓存跳转（写穿+双删）、MQ 异步聚合（幂等/对账/断链追平）、创建幂等、并发不撞码、限流、Testcontainers CI、bench、prod profile；tag `v1.0.0` |

## 许可证

个人学习 / 面试项目，未设开源许可证条款时可按私有仓库使用。
