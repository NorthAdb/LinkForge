# REST API 参考

所有管理接口返回统一 JSON 包装：`{"code": 0, "message": "ok", "data": ...}`。每个响应均附带 `X-Correlation-Id` 响应头以便日志关联。

- **鉴权方式**：
  - **JWT**：`Authorization: Bearer <accessToken>`（适用于所有管理接口）
  - **API Key**：`X-API-Key: lfk_<prefix>_<secret>`（仅允许调用 `/api/links/**`，混发 JWT 与 API Key 返回 `400`）
- **通用错误语义**：
  - `401`：未携带凭证、凭证过期或无效
  - `403`：角色不足、强制改密拦截（`PASSWORD_CHANGE_REQUIRED`）或 API Key 越权访问非链接管理接口
  - `404`：资源不存在或跨租户/跨用户越权访问（统一 404，不泄露他人资源存在性）
  - `409`：租户名/用户名/短码冲突、乐观锁版本冲突（返回 `data.currentVersion`）或幂等键请求体不一致
  - `429`：触发限流或配额，响应头包含 `Retry-After`
  - `503`：认证存储不可用或未配置必需加密主密钥

> 本地 `dev` 环境下可访问 `http://localhost:8080/swagger-ui/index.html` 进行在线调试（`prod` 自动关闭）。

---

## 1. 认证与会话

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `POST` | `/api/auth/register` | 公开 | 注册全新租户及首位 `ADMIN` 用户，返回 Access + Refresh Token（IP 限流） |
| `POST` | `/api/auth/login` | 公开 | 租户 + 用户名 + 密码登录，返回 Access + Refresh Token（IP + 账号双桶限流，恒定 BCrypt 耗时） |
| `POST` | `/api/auth/refresh` | 公开 | 使用 Refresh Token 单次原子轮换新令牌对；超时重用旧 Token 触发整族撤销 |
| `POST` | `/api/auth/logout` | 公开 | 撤销当前 Refresh Token 所属会话族（幂等） |
| `POST` | `/api/auth/accept-invitation` | 公开 | 凭一次性邀请码加入目标租户并直接登录（IP 限流） |
| `POST` | `/api/auth/logout-all` | **仅 JWT** | 撤销当前用户全部 Refresh Token 并自增 `token_version`，使全部旧会话即时失效（API Key 拒绝 403） |
| `POST` | `/api/auth/change-password` | **仅 JWT** | 校验旧密码后修改密码、清除强制改密标记并吊销全部会话（API Key 拒绝 403） |

---

## 2. 租户邀请与成员管理

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `POST` | `/api/tenant/invitations` | JWT (`ADMIN`) | 创建一次性租户邀请（默认 `MEMBER`，可选 `ADMIN`，默认 7 天有效）；明文邀请码仅返回一次 |
| `GET` | `/api/tenant/invitations` | JWT (`ADMIN`) | 查询待接受邀请列表（不含明文 token） |
| `DELETE` | `/api/tenant/invitations/{id}` | JWT (`ADMIN`) | 撤销未使用的邀请 |
| `GET` | `/api/tenant/members` | JWT (`ADMIN`) | 查询本租户成员列表 |
| `PATCH` | `/api/tenant/members/{userId}` | JWT (`ADMIN`) | 修改成员角色或启用/禁用（含行锁防并发降级最后一名 `ADMIN`） |
| `DELETE` | `/api/tenant/members/{userId}` | JWT (`ADMIN`) | 逻辑移除成员（凭据即时失效，已创建链接与 Webhook 保留为租户资产） |
| `POST` | `/api/tenant/members/{userId}/reset-password` | JWT (`ADMIN`) | 生成一次性临时密码、置强制改密标记，并在同事务内永久撤销该成员全部会话与 API Key |

---

## 3. 短链生命周期、批量与物料

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `POST` | `/api/links` | JWT / API Key | 创建短链。支持 `customCode`（4–16 位区分大小写）、`expireAt`、`accessPassword`、`tags`（≤10）、`utm*` 写时合并、`variants`（≤10 组权重/条件路由）、`Idempotency-Key`（MySQL 同事务幂等，同键异体 409） |
| `GET` | `/api/links` | JWT / API Key | 分页列表（`page`、`size` 1..100、`keyword` 子串、`tag` 整词筛选，可组合）；`TENANT` Scope Key 可见全租户，其余仅本人 |
| `GET` | `/api/links/{code}` | JWT / API Key | 短链详情，含当前 `version`、`passwordProtected`、`tags` 与 `variants` |
| `PATCH` | `/api/links/{code}` | JWT / API Key | 部分更新目标 URL/标题/过期时间/标签/密码（`accessPassword` 或 `clearAccessPassword:true`）与 `variants`（整表替换）；替换规则建议携带 `expectedVersion` 防并发覆盖 |
| `POST` | `/api/links/{code}/disable` | JWT / API Key | 停用短链（推进版本，不影响过期时间） |
| `POST` | `/api/links/{code}/enable` | JWT / API Key | 重新启用短链（推进版本） |
| `DELETE` | `/api/links/{code}` | JWT / API Key | 逻辑删除短链（**短码永久保留不可复用**） |
| `GET` | `/api/links/export` | JWT / API Key | 导出短链列表 CSV（UTF-8 BOM，上限 1 万行，支持 `keyword`/`tag` 筛选，含电子表格公式中和，永不导出密码） |
| `POST` | `/api/links/import` | JWT / API Key | 批量导入 CSV（multipart 字段 `file`，同步处理 ≤100 数据行，部分成功并返回文件行号与原因；支持 `Idempotency-Key` 与独立导入限流） |
| `GET` | `/api/links/{code}/qr.png` | JWT / API Key / 签名分享 | 生成短链二维码 PNG（`size` 128–1024、`margin` 0–4、`ec` L/M/Q/H）；码面恒指向 `{public-base-url}/r/{code}` |
| `POST` | `/api/links/{code}/qr-share` | JWT / API Key | 生成短时 HMAC 签名分享链接（`ttlSeconds` 1–3600，默认 300）用于免登录下载 QR 图 |

---

## 4. 路由规则预览与版本历史

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `POST` | `/api/links/{code}/preview` | JWT / API Key | 只读模拟路由匹配：传入 `device`、`os`、`language`、带偏移量 ISO 8601 `at`，以及可选 `draft` 或 `version`（缺省用当前版），返回候选、权重、概率与回退原因 |
| `GET` | `/api/links/{code}/versions` | JWT / API Key | 分页查看历史发布版本（`beforeVersion` 游标，每页最多 20 条） |
| `GET` | `/api/links/{code}/versions/{version}` | JWT / API Key | 读取指定历史版本的不可变路由快照 |
| `POST` | `/api/links/{code}/versions/{version}/rollback` | JWT / API Key | 回滚至历史版本规则（必须提交 `expectedVersion`）；生成新版本号，保留当前启停状态、密码与过期时间 |

---

## 5. 点击统计与 A/B 诊断

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `GET` | `/api/links/{code}/stats?days=7` | JWT / API Key | 窗口总点击、精确 UV（按 IP 去重）与按天序列（`days` 1..90）；同一可重复读快照事务内查询保证口径自洽 |
| `GET` | `/api/links/{code}/stats/breakdown` | JWT / API Key | 异步预聚合维度分布（`dim=device\|referer_host\|os\|browser\|variant`，`days` 1..90，口径为点击数） |
| `GET` | `/api/links/{code}/stats/versions` | JWT / API Key | 按实际生效路由版本归因统计（`days=7`，可选 `version`；返回 `from`、`asOf`、`timezone`、`totalClicks` 与 `buckets`） |
| `GET` | `/api/links/{code}/stats/ab-report?days=7` | JWT / API Key | A/B 抽签分布卡方拟合优度诊断（含 Wilson 95% CI、p 值与适用性门控 `NOT_APPLICABLE` 理由码） |
| `GET` | `/api/links/{code}/clicks?page=&size=` | JWT / API Key | 分页查看原始点击明细（时间 / IP / UA / Referer / 变体 / 版本） |
| `GET` | `/api/links/{code}/clicks/export?days=30` | JWT / API Key | 流式导出原始点击明细 CSV（`StreamingResponseBody`，`days` 1..90，上限 10 万行，前置探测 `X-Export-Truncated` 头并含公式中和） |

---

## 6. 公开跳转与解锁

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `GET` | `/r/{code}` | 公开 | 302 重定向至生效目标，并按策略记录点击（非人预取/具名预览 bot 照常 302 但不计数；受密码保护时返回 200 解锁页；命中门禁返回 403 拦截页或 200 警示页） |
| `HEAD` | `/r/{code}` | 公开 | 探测短链状态（302 / 401 / 403 / 404 / 410），**不写明细、不发 MQ、不计 UV** |
| `POST` | `/r/{code}/unlock` | 公开 | 密码短链解锁（先两级限流后 BCrypt 校验）；成功签发 `HttpOnly` 签名 Cookie `lf_ac_{code}`（默认回 303，表单带 `flow=browser` 回同源继续页），密码错误回 401 |

---

## 7. API Key、Webhook 与运维端点

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| `POST` / `GET` / `DELETE` | `/api/keys`、`/api/keys/{id}` | **仅 JWT** | 创建/查询/吊销 API Key；`TENANT` Scope 仅租户 `ADMIN` 可签发；明文仅创建时展示一次 |
| `PUT` / `GET` / `DELETE` | `/api/webhooks/endpoint` | **仅 JWT** | 配置/查询/删除当前租户唯一点击 Webhook 端点（支持 `PER_CLICK` 与 `AGGREGATE` 模式；查询返回 `whsec_****` 掩码，不回显明文与密文） |
| `POST` | `/api/webhooks/endpoint/rotate-secret` | **仅 JWT** | 轮换当前租户 Webhook 端点签名密钥（AES-256-GCM 加密落库，新明文仅响应一次） |
| `POST` | `/api/admin/bloom/rebuild` | JWT (`ADMIN`) + `X-Admin-Token` | 手动触发本实例 Bloom 过滤器旁路无阻塞重建（须匹配 `LINKFORGE_ADMIN_OPS_TOKEN`，未配置 fail-closed 返回 403） |
| `GET` | `/api/health` | 公开 | 轻量应用存活响应（无下游依赖探测，用于基础连通性检查） |
| `GET` | `/actuator/health` | 公开（`prod` 鉴权） | 应用及 MySQL / Redis / RabbitMQ 健康探针 |
| `GET` | `/actuator/metrics/**` | JWT | Micrometer 运行时指标查询 |
| `GET` | `/actuator/prometheus` | Scrape Token | Prometheus 抓取端点（`Authorization: Bearer <LINKFORGE_METRICS_SCRAPE_TOKEN>`，未配则 fail-closed 401） |
