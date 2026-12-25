# 路由、缓存与版本一致性设计

本文档描述 LinkForge 的 302 跳转热路径、缓存与防穿透防线、不可变路由版本快照、动态 A/B 规则与短链生命周期管理设计。

---

## 1. 跳转热路径（`GET` / `HEAD /r/{code}`）

```mermaid
flowchart TD
    REQ["GET / HEAD /r/{code}"] --> RL["1. Redis Lua 滑动窗口限流\n(按可信客户端 IP)"]
    RL -->|"超限"| R429["429 + Retry-After"]
    RL -->|"放行"| BLOOM["2. 进程内 Guava Bloom 过滤器\n(双缓冲原子重建 + pub/sub 同步)"]
    BLOOM -->|"不存在"| R404A["404\n(零缓存/零 DB 穿透)"]
    BLOOM -->|"可能存在"| L1["3. L1 UrlLocalCache 命中?\n未命中则查 Redis 空值缓存"]
    L1 -->|"命中空值缓存"| R404B["404\n(零 DB 穿透)"]
    L1 -->|"放行"| DB["4. MySQL uk_code 权威行读\nstatus / expire_at / pwd / link_version"]
    DB -->|"缺失/停用"| R404C["404 (缺失写空值缓存)"]
    DB -->|"过期"| R410["410 Gone"]
    DB -->|"有效"| GATE["域名 BLOCK(403) → 密码锁(200/401) → WARN(200)"]
    GATE -->|"放行"| SNAP["5. 不可变快照 RoutingSnapshotCache L1\n冷未命中 → SingleFlight → lf_link_version"]
    SNAP --> PICK["动态 MatchRule 收窄 + 权重抽签\n最终目标门禁复查"]
    PICK --> R302["302 Location + Fail-Open 点击与 Outbox 写入"]
```

### 五步判定详解

1. **滑动窗口限流**：通过 `ClientIps.resolve()` 提取客户端 IP，执行 Redis ZSET + Lua 滑动窗口限流；超限返回 `429` 与 `Retry-After`，Redis 异常显式 fail-open。
2. **Bloom 过滤器防穿透（前置至 DB 之前）**：进程内 `CodeBloomFilter.mightContain(code)` 判定为 `false` 时立即返回 `404`（递增 `linkforge.bloom.rejected`），不触碰 Redis 与 MySQL。
   - **跨实例同步**：新建短码（含批量 CSV 导入）后经 Redis pub/sub（`linkforge:bloom:put`）广播至各实例并清理对应空值缓存。
   - **双缓冲原子重建与运维门禁**：定时（24h）与手动重建在后台完整灌注本地 `fresh` 过滤器，同时通过无锁暂存集（`rebuildStaging`）捕获重建窗口内并发新增的短码，在原子替换 `volatile` 引用前后回放，且读侧未命中时复查暂存集，彻底消除重建期假阴性 404；重建失败时保留线上旧过滤器。手动触发端点 `POST /api/admin/bloom/rebuild`（`BloomAdminController`）除租户 `ADMIN` JWT 外，须携带匹配 `LINKFORGE_ADMIN_OPS_TOKEN` 的 `X-Admin-Token` 请求头（常量时间比对，未配置 fail-closed 返回 `403`）。
   - **已知边界**：经典 Bloom 过滤器位不可删除，逻辑删除的短码仍可能占一位并透传到权威行读返回 `404`。
3. **L1 提示与 Redis 空值缓存（前置至 DB 之前）**：
   - 热短码命中本进程 Caffeine `UrlLocalCache` L1 时，跳过 Redis 空值探针与后置 L2 同步，避免冗余 Redis RTT；
   - L1 未命中时查询 Redis 空值缓存（`linkforge:absent:{code}`），命中直接返回 `404`（递增 `linkforge.cache.absent.hit`），避免反复不存在短码击穿数据库。
4. **MySQL 主库权威行读与门禁**：通过 `ShortLinkRowLoader` 按唯一索引 `uk_code` 读取实时 `status`、`expire_at`、`access_password_hash`、`link_version` 与 `original_url`。
   - 保证停用、过期、密码修改与版本发布对后续新请求立即生效，杜绝旧缓存放行已停用或违规短链；若发现本地 L1 残留已删记录则自动自愈剔除。
   - 依序执行：`域名 BLOCK (403)` → `密码短链 HMAC Cookie 校验（畸形 Base64 安全返回 false 不报 500）` → `域名 WARN (200)`。域名门禁由 `TargetPolicy` 基于规范化 host 的 `O(labels)` 后缀 `Set` 查表判定，`PhishingPolicy.reload()` 每次基于不可变基础属性与当前名单文件重建（配置文件删行即时生效，详见 [安全与认证设计](security-and-auth.md#本地域名名单门禁)）。
5. **不可变版本快照缓存 + SingleFlight + 路由抽签**：
   - `lf_link_version` 中的 `(linkId, linkVersion)` 快照为**只追加、不可变**记录（任何编辑、启停或回滚均递增 `link_version`）。
   - `RoutingSnapshotCache`（有界 Caffeine L1，默认上限复用 `linkforge.l1.maximum-size` = `10,000`，`expireAfterAccess = 10m`，指标 `linkforge.snapshot.l1{result=hit|miss}`）直接缓存不可变快照，**无需跨实例失效广播**，热跳转对 `lf_link_version` 做到**零数据库查询**。
   - 冷未命中时进入进程内 `SingleFlight`（按 `(code, linkVersion)` 合并并发回源，默认等待 `500ms`，超时独立回源，leader 遇 `Throwable` 均正确传播异常唤醒跟随者）。
   - 单目标短链直接使用主记录 URL；多变体短链按动态规则收窄并抽签，对最终目标复查可渲染性与域名门禁后返回 `302`。

---

## 2. 版本化发布、草稿预览与安全回滚

- **部分更新与乐观锁**：`PATCH /api/links/{code}` 仅更新请求体显式提供的字段，避免迟到的标题编辑覆写并发停用状态；替换整组路由规则时建议提交已读 `expectedVersion`，若版本过期返回 HTTP `409` 及 `data.currentVersion`。
- **同事务版本快照**：创建、编辑、停用、启用与回滚均递增 `link_version`，并在同一 MySQL 事务中写入 `lf_link_version` 不可变历史快照。
- **只读预览（`POST /api/links/{code}/preview`）**：与线上跳转复用同一套候选匹配与权重计算逻辑，支持基于草稿（`draft`）、指定历史版本（`version`）或当前生效版本，结合模拟 `device` / `os` / `language` / 带偏移量 ISO 8601 `at` 预览命中候选、概率与回退原因，零副作用。
- **非破坏性回滚（`POST /api/links/{code}/versions/{version}/rollback`）**：强制校验 `expectedVersion`；回滚生成一个新的递增版本号（保留完整审计链路），恢复目标版本的路由规则，同时**保持当前启停状态、访问密码与过期时间不变**（恢复投放须显式调用 `/enable`）。
- **版本边界与归因**：变更提交后开始的新请求立即读取新版本；已在途并读取到旧版本的并发请求可按旧快照安全完成。每次跳转实际生效的 `link_version` 与 `variant` 随点击明细与 Outbox 一同落盘，后续再发布新版本不污染历史点击归因。

---

## 3. 动态条件路由与 A/B 权重分流

- **一码多目标**：每条短链支持配置 `0..10` 条变体（`lf_link_variant`，`key` 区分大小写、`weight` 为 `1..10000` 相对正整数）；无变体时直接跳转 `original_url`。
- **动态匹配规则（`matchRule`）**：每条变体可选配置 `devices`、`os`、`languages`、`timeWindows`（键内 OR、键间 AND；写入严格校验，跳转读时容错降级为通配）。
  - **跨午夜时间窗语义**：当 `from > to`（如周一 `23:00` → 次日 `02:00`），午夜后尾段按**开窗日**（起始日）的星期判定。
  - **兜底不指空**：抽签前先按请求特征收窄候选集；若无变体命中规则，则自动回退到全体变体按权重抽签，保证永远可跳转。
- **A/B 分布拟合诊断**：`GET /api/links/{code}/stats/ab-report` 对观测点击分布与配置权重执行卡方拟合优度检验（含 Wilson 95% 置信区间与手写 p 值），用于排查抽签管线或缓存偏差（非转化率实验）。若链路启用了条件路由（`CONDITIONAL_ROUTING`）、报告窗口内修改过变体配置或存在孤儿历史桶（`CONFIG_CHANGED_IN_WINDOW`）、配置历史早于窗口不可证（`CONFIG_HISTORY_UNKNOWN`）或变体少于两条（`TOO_FEW_VARIANTS`），返回 `verdict=NOT_APPLICABLE` 及理由码。

---

## 4. 短链创建幂等、检索、CSV 批量与物料

- **区分大小写短码与防撞**：短码列使用 `utf8mb4_0900_bin`（NO PAD），随机生成靠 `uk_code` 唯一索引兜底重试；内置保留字（`admin`、`login`、`actuator` 等，大小写不敏感）防路由冲突；逻辑删除后短码永久保留不可复用。
- **MySQL 同事务单条建链幂等（Flyway V21）**：`POST /api/links` 携带 `Idempotency-Key` 时，按租户与用户维度在同一 MySQL 事务中提交短链、初始版本快照与原创建响应。同键同体在默认 24 小时窗口内直接重放原响应（不占用建链限流，即使 Redis 停服仍可正常重放）；同键异体（请求指纹含密码 HMAC）返回 `409 IDEMPOTENCY_KEY_REUSED`。迁移窗口内若 MySQL 未命中，自动回退读取未过期的旧 Redis 幂等记录。
- **租户隔离检索与索引（Flyway V22）**：`pageOwn()` 与 `getOwnedLink()` 始终强制带入 `tenant_id` 条件（非 `TENANT` Scope Key 附加 `created_by`），由复合索引 `idx_link_tenant_creator_del_id (tenant_id, created_by, deleted, id)` 支撑；支持规范化标签（`tags`，≤10 个小写标签整词筛选）与关键词子串组合检索。
- **同步批量 CSV 导入（`POST /api/links/import`）**：自研零依赖 RFC4180 解析器，面向 ≤100 行同步 multipart 上传。结构性错误（>256 KiB、缺 `original_url` 列、超 100 行、未闭合引号）在任何写库前整单返回 `400`；数据行逐行复用单链创建事务实现**部分成功**，失败明细精确返回**文件行号**（表头=1）与脱敏原因；使用独立导入限流（不占创建配额）及 Redis 租约幂等。
- **QR 物料与 UTM 写时合并**：ZXing `3.5.3` 按需渲染 PNG（码面恒指向 `{public-base-url}/r/{code}`，不泄露任何凭据），支持短时 HMAC 签名分享链接（`ROLE_QR_SHARE`，无匿名公开 PNG 路由）；标准 `utm_*` 参数在建链/改链时合并写入 `original_url`（不覆盖已有同名参数），跳转热路径零改动。

---

## 5. 短链核心服务拆分与生命周期

为保持热路径、写路径与批量任务边界清晰，短链领域已拆分为四个职责单一的核心服务，并由薄门面 `ShortLinkService`（约 120 行）对外兼容委托：

- **`RedirectResolutionService`**：承接 `GET/HEAD /r/{code}` 与 `/r/{code}/unlock` 跳转热路径（`RedirectController` 直接注入调用），包含 Bloom/L1/空值缓存防线、权威行读、`RoutingSnapshotCache` + `SingleFlight`、门禁/密码锁校验、动态抽签与 fail-open 点击记账。
- **`ShortLinkCrudService`**：承接单条短链创建（协调 `LinkCreateIdempotency`）、租户分页检索、详情、局部更新、启停、逻辑删除、CSV 导出与缓存失效，并通过 `@PreDestroy` 优雅关闭延迟双删清理线程池。
- **`LinkRoutingVersionService`**：承接只读规则草稿预览（`/preview`）、历史版本列表与详情、以及基于 `expectedVersion` 的非破坏性回滚（`/rollback`）。
- **`LinkBulkImportService`**：承接同步 RFC4180 CSV 批量导入（`ImportIdempotencyLease`、行级校验与部分成功行号回溯）。
