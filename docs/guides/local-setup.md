# 本地运行与排错指南

本指南提供 Windows PowerShell、macOS / Linux / Git Bash 以及纯 Docker 构建的完整本地启动、端到端冒烟验证与常见问题排查步骤。

## 前置依赖

| 依赖 | 版本要求 | 说明 |
|------|----------|------|
| **JDK** | 17+ | 编译目标为 Java 17 字节码（本机 JDK 21 可直接编译和运行） |
| **Maven** | 3.9+ | 无本地 Maven 时可使用下方 Docker 镜像构建 |
| **Docker Desktop** | 近期版本 | 容器化运行 MySQL 8 / Redis 7 / RabbitMQ 4.4.1（及可选 Prometheus / Grafana） |

> 宿主机上直接运行 Spring Boot `jar` 进程（默认监听 `8080`），MySQL / Redis / RabbitMQ 由根目录 `docker-compose.yml` 编排。建议准备两个终端窗口：**窗口 A** 前台运行 Java 应用，**窗口 B** 执行冒烟请求与验证脚本。

---

## 第一步：准备环境变量并启动依赖容器

在仓库根目录执行。首次运行会从 `.env.example` 复制 `.env`（已加入 `.gitignore`，切勿提交真实口令）。

**macOS / Linux / Git Bash：**

```bash
test -f .env || cp .env.example .env
docker compose up -d
docker compose ps
```

**Windows PowerShell：**

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
docker compose ps
```

> - 默认 `docker compose up -d` 启动 `mysql`、`redis`、`rabbitmq` 3 个容器（Prometheus / Grafana 位于 `observability` profile，按需开启）。
> - 等待 `docker compose ps` 中三项依赖均变为 **`healthy`** 再启动应用（首次初始化空 MySQL 数据卷可能需要 1–5 分钟）。
> - `docker-compose.yml` 复用旧版（3.13.x）RabbitMQ 数据卷时请先按 [RabbitMQ 升级与冷恢复](operations-and-drills.md#rabbitmq-升级与冷恢复) 迁移；全新卷可直接使用默认 4.4.1 镜像。

---

## 第二步：编译打包

**使用本机 Maven（跨平台）：**

```bash
# macOS / Linux / Git Bash
mvn -q -DskipTests package
```

```powershell
# Windows PowerShell（-D 参数需加引号）
mvn -q "-DskipTests" package
```

**无本机 Maven 时使用 Docker 构建：**

```bash
# macOS / Linux / Git Bash（Git Bash 需设 MSYS_NO_PATHCONV=1 防止路径改写）
MSYS_NO_PATHCONV=1 docker run --rm -v "$PWD":/app -v linkforge_m2:/root/.m2 -w /app \
  maven:3.9-eclipse-temurin-17 mvn -B -DskipTests package
```

```powershell
# Windows PowerShell
docker run --rm -v "${PWD}:/app" -v linkforge_m2:/root/.m2 -w /app `
  maven:3.9-eclipse-temurin-17 mvn -B -DskipTests package
```

构建产物位于 `target/linkforge-3.1.0.jar`。

---

## 第三步：导入环境变量并启动服务（窗口 A）

Spring Boot 不会自动加载 `.env` 文件，需先将变量导入当前终端会话再运行 `java -jar`（默认 `dev` profile，端口 `8080`）。

**macOS / Linux / Git Bash：**

```bash
set -a
source .env
set +a
java -jar target/linkforge-3.1.0.jar
```

**Windows PowerShell：**

```powershell
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
  $name, $value = $_.Split('=', 2)
  Set-Item -Path "Env:$($name.Trim())" -Value $value
}
java -jar target/linkforge-3.1.0.jar
```

也可在导入环境变量后直接执行 `mvn spring-boot:run`。看到以下日志即表示服务启动就绪（Flyway 自动建表并完成 Bloom 过滤器初始化）：

```text
Tomcat started on port 8080 (http)
Started LinkForgeApplication
```

> 启动日志中的 `Using generated security password` 为 Spring Security 默认提示，登录请使用 `.env` 中的 `LINKFORGE_BOOTSTRAP_TENANT` / `LINKFORGE_BOOTSTRAP_USERNAME` / `LINKFORGE_BOOTSTRAP_PASSWORD`。

---

## 第四步：端到端冒烟验证（窗口 B）

### 方式一：运行一键冒烟脚本（推荐）

脚本自动读取 `.env` 并验证健康检查、注册/登录、建链、302 跳转、缓存与停用 404，最终输出 `SMOKE OK`。

```bash
# macOS / Linux / Git Bash
bash scripts/smoke.sh
```

```powershell
# Windows PowerShell（调用 Git Bash）
& "C:\Program Files\Git\bin\bash.exe" scripts/smoke.sh
```

> 注意：`smoke.sh` 每轮会注册测试账号；开放注册默认限流 5 次 / 10 分钟 / IP，短时间连续多跑会触发 429，等待窗口恢复后再跑即可。

### 方式二：手动 curl 验证

**macOS / Linux / Git Bash：**

```bash
set -a && source .env && set +a

curl -s http://localhost:8080/actuator/health

TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"tenantName":"'"${LINKFORGE_BOOTSTRAP_TENANT:-demo}"'","username":"'"${LINKFORGE_BOOTSTRAP_USERNAME:-admin}"'","password":"'"${LINKFORGE_BOOTSTRAP_PASSWORD}"'"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["token"])')

CREATE=$(curl -s -X POST http://localhost:8080/api/links \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"originalUrl":"https://example.com"}')
printf '%s\n' "$CREATE"
CODE=$(printf '%s' "$CREATE" | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["code"])')
curl -s -D - -o /dev/null "http://localhost:8080/r/$CODE"
```

**Windows PowerShell**（注意使用 `curl.exe`，避免 PowerShell 内置 `curl` 别名）：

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

预期响应要点：
- `/actuator/health` 中总状态及 `db`、`redis`、`rabbit` 均为 `"status":"UP"`。
- `POST /api/links` 返回 `{"code":0,"message":"ok","data":{"id":...,"code":"...","originalUrl":"https://example.com","shortPath":"/r/..."}}`（短码位于 `data.code`）。
- `GET /r/{code}` 返回 `HTTP/1.1 302` 且 `Location: https://example.com`。

---

## 内置入口与 Web 控制台

| 入口 | 地址 | 说明 |
|------|------|------|
| **Web 控制台** | `http://localhost:8080/` | 单文件零构建管理台（登录/注册/邀请接受/强制改密、短链 CRUD 与标签搜索、规则预览/版本发布/回滚、按版本归因统计、CSV 导入导出、密码保护、API Key 与 Webhook 管理）；`prod` profile 自动关闭 |
| **OpenAPI / Swagger UI** | `http://localhost:8080/swagger-ui/index.html` | SpringDoc 自动生成交互文档；`prod` profile 自动关闭 |
| **健康检查** | `http://localhost:8080/actuator/health` | `prod` 下自动收紧为 `when_authorized` |

> 控制台的核心路由预览、版本发布、并发冲突、回滚与版本归因流程均已纳入 CI 的 Playwright / Chromium 端到端回归测试（`.github/workflows/ci.yml` `route-console` 任务）。后端提供的租户成员列表/改角色/移除/重置与原始点击导出接口暂未在单文件控制台内增加操作按钮，可通过 REST API 或 Swagger UI 直接调用。

---

## 常见排错

- **启动失败：缺少必填环境变量**
  `LINKFORGE_BOOTSTRAP_PASSWORD`、`SPRING_DATASOURCE_PASSWORD`、`SPRING_RABBITMQ_PASSWORD`、`JWT_SECRET`（至少 32 字符）均无代码默认值，请确认已在当前终端导入 `.env`。
- **PowerShell 报 `is not recognized` 或 `curl` 参数报错**
  PowerShell 不支持 bash 的 `source`、`export`、行末 `\` 和 `$(...)` 嵌套替换，且 `curl` 默认指向 `Invoke-WebRequest`。请使用 `Get-Content` 循环导入变量并显式调用 `curl.exe`。
- **新终端建链返回 401 或跳转返回 404**
  导入 `.env` 不会自动生成 JWT，需先调用 `/api/auth/login` 获取 `data.token`；跳转请求请使用建链响应中的 `data.code`，而非占位符 `/r/CODE`。
- **MySQL 报 `Access denied for user 'linkforge'` (1045)**
  `MYSQL_PASSWORD` 仅在数据卷 `linkforge_mysql_data` 首次初始化时生效。后续仅修改 `.env` 不会更改库内密码：请保持 `SPRING_DATASOURCE_PASSWORD` 与初始化时一致，或在确认可清空数据时执行 `docker compose down -v && docker compose up -d`。
- **本机代理（Clash / Surge）开启 Fake-IP 导致保存公网 Webhook 返回 400**
  Fake-IP 常用的 `198.18.0.0/15` 网段会被 Webhook SSRF 防护拦截。联调公网回调前请关闭 Fake-IP 或切换为 `redir-host` 模式。
- **Linux 下 Prometheus 无法抓取宿主机应用或 `scrape-token` 权限被拒**
  详见 [可观测性指南](observability.md#常见问题与-linux-权限说明)。
