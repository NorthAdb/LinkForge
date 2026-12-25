# LinkForge 无屏技术面口述与连环深挖手册

> 真实春招技术面中，面试官手里通常只有你简历上短短 3–4 行项目描述，**全程没有“共享屏幕跑 Demo”的环节**，考验的是你能否**只靠口述（或简单白板画图）在 1–2 分钟内建立清晰架构画面，并接住 3–4 层连续技术追问**。
>
> *注：如极少数终面/主管面主动要求“现场跑一下看看”，文末折叠附录仍保留一键演示命令。*

---

## 一、30 秒开场钩子（回答“介绍一下你简历上这个项目”）

> **策略**：不要像报菜名一样念功能清单（“我做了登录、增删改查、二维码……”），而是用 **“场景定位 + 3 个硬核工程主线 + 实证结果”** 主动把面试官引导到你最稳的深挖区。

**可直接背熟的口述模板（约 35 秒）：**

> “LinkForge 是我基于 Spring Boot 3、MySQL、Redis 和 RabbitMQ 做的一个多租户短链投放与点击分析平台。它不只是做一个短码映射跳转，我重点打了三条真实业务里的工程主线：
>
> 第一条是**版本化投放与一致性读路径**：运营可以预览、乐观锁发布和回滚路由规则；跳转热路径上我用 Bloom 过滤、空值缓存、主库轻量状态读加上不可变版本快照本地 L1 和 SingleFlight，既保证停用改密实时生效，又把热路径规则快照查库降到了 0；
>
> 第二条是**高可靠点击统计管道**：采用 Transactional Outbox 同事务落库，Outbox 和 Webhook Relay 都用 `FOR UPDATE SKIP LOCKED` 短事务租约做多实例并发排空，结合 RabbitMQ Confirm/Return 和消费端 `eventId` 唯一键防丢防重；
>
> 第三条是**多租户纵深安全与工程验证**：覆盖双令牌轮换撤族、Redis Lua 滑窗限流、MySQL 事务建链幂等和防 DNS Rebinding 的 Webhook SSRF 拦截，并且写了 600 多个单元和 Testcontainers 集成测试，在 CI 里跑了双 Relay、对账和故障隔离演练。”

*（说完停顿半秒，自然接一句：“老师您对哪一块更感兴趣？比如读路径缓存一致性、Outbox 异步管道，还是并发与安全这块，我可以展开讲。”——把节奏握在自己手里。）*

---

## 二、90 秒无屏画架构（当面试官说“展开讲讲整体架构和核心链路”）

如果面试官让你展开讲整体设计，脑子里按 **“一读、一写、一异步”** 三个层次平铺，听众零压力就能听懂：

1. **写链路（建链与版本发布）**
   - 创建短链通过 `Idempotency-Key` 在同一个 MySQL 事务里写短链主表、初始路由版本快照和幂等结果表（所以 Redis 挂了重放依然准确，同键异体直接 `409`），短码用 `utf8mb4_0900_bin` 区分大小写并靠唯一索引防撞重试。
   - 运营改规则时先走只读预览接口，发布和回滚必须带 `expectedVersion` 乐观锁防并发覆写，每次变更都生成不可变 `lf_link_version` 快照，新请求切新版本、在途请求跑完旧版本，历史点击归因不被污染。
2. **读链路（`/r/{code}` 302 热路径）**
   - 依次过 5 道门：**① Redis Lua 滑窗限流**（用 Redis `TIME` 消时钟漂移，挂了 fail-open） → **② 进程内 Guava Bloom + Redis 空值缓存前置挡死无效短码穿透** → **③ `uk_code` 查主库实时状态/过期/密码/当前版本号** → **④ 域名 BLOCK/密码锁/WARN 门禁 + 有界 Caffeine L1 读不可变 `(linkId, linkVersion)` 路由快照**（冷未命中由 `SingleFlight` 合并回源） → **⑤ 动态条件收窄与权重抽签返回 302**。
3. **异步管道（点击分析与 Webhook）**
   - 合格的 `GET` 在返回 302 前同事务写点击明细与 `lf_outbox`（事务外捕获 DB 异常 fail-open，MySQL 只读也不把 302 变 500）。
   - `ClickOutboxRelay` 在短事务里用 `FOR UPDATE SKIP LOCKED` 认领租约，事务外发 RabbitMQ，收到 Confirm 且未触发 Mandatory Return 才标 `SENT`；消费端先插 `lf_consumed_event(UNIQUE event_id)` 幂等去重，再更新多维预聚合和 Webhook 投递表，另由 7 天有界窗口的 Reconciler 和离线对账脚本兜底。

---

## 三、面试官 5 大高频切入点 × 三层连环追问

真实面试中，面试官几乎一定会挑简历上的某一条连问 3 轮（**L1 原理 → L2 极端并发/故障 → L3 100x 规模怎么演进**）。下面按 5 个最容易被盯上的方向备好弹药。

### 切入点 1：跳转读路径与缓存一致性

- **L1：既然用了多级缓存，为什么跳转热路径每次还要查一次 MySQL `lf_short_link`？这不算缓存没起作用吗？**
  - **高分答法**：这是**刻意做的强一致取舍**。短链场景里如果一条违规/过期/改密链接被停用了，继续放行 10 秒甚至 1 分钟都是安全事故。所以我把流量拆成三类处理：① 占比高且易受攻击的**无效短码**，在到 DB 之前全部被进程内 Bloom 和 Redis 空值缓存拦死（零 DB 穿透）；② 体积大、解析重的**多变体动态路由规则快照**，因为 `(linkId, linkVersion)` 不可变，完全放进本地 Caffeine L1，同机 Linux 压测里每 500 热请求快照表查询从 `217–254` 次降到了 **`0`**；③ 唯一保留的一次 DB 读是走主键/唯一索引 `uk_code` 的极轻单行状态读，用来换取停用、过期、改密和切版的毫秒级生效。
- **L2：Bloom 过滤器定时全量重建期间，如果旧的刚清空、新数据还没灌完，或者重建中途有新建短链进来，会不会误杀返回 404？**
  - **高分答法**：我踩过/专门修了这个竞态。重建绝不原地清空线上过滤器：先在后台新建局部 `fresh` 过滤器并全量从 DB 灌注，同时开启一个无锁并发集合 `rebuildStaging` 记录重建窗口内新创建的短码；灌注完后先把 `staging` 回放到 `fresh`，再原子替换 `volatile` 引用，并且读路径在重建期间若 `mightContain` 为 false 会兜底复查一次 `staging`，彻底消除重建期假阴性 404；如果重建中途 DB 报错直接丢弃 `fresh`，线上旧过滤器不受影响。
- **L3（扩容压力测试）：如果现在流量涨 100 倍，单靠主库扛不住每次跳转都查 `uk_code`，你会怎么演进？**
  - **高分答法**：分三步平滑演进，而且现有版本号模型天然兼容：① **读写分离 + 主库状态短 TTL 缓存**：把主记录状态也缓存在 Redis/本地 L1（比如 3–5 秒极短 TTL）配合现有 Redis pub/sub 主动失效广播，把 99% 热流量挡在缓存层，只接受亚秒级广播延迟；② **热点 Key 探测与本地多级承接**：针对突发爆款短链（如明星微博/大促），在进程内 L1 承接并由现有 `SingleFlight` 防缓存过期瞬间击穿；③ **分库分表/只读副本**：按 `code` 哈希做读副本或分片，因为跳转和版本快照天然以 `code` / `link_id` 为分区键，无跨分片事务。

---

### 切入点 2：Outbox、RabbitMQ 与统计一致性

- **L1：为什么不直接业务写完就发一条 RabbitMQ？多搞一张 `lf_outbox` 表不是多一次写库吗？**
  - **高分答法**：直接双写 DB + MQ 有两个经典死穴：一是无法保证原子性（DB 提交了 MQ 网络抖动或进程崩溃就永久丢消息，或者先发 MQ 后 DB 回滚产生脏消息）；二是把 MQ 的网络 RTT 和抖动耦进了 302 热路径。同事务写 `lf_outbox` 把跨进程分布式事务降维成单库本地事务，热路径零 MQ I/O，RabbitMQ 停服期间点击一条不丢，恢复后自动追平。
- **L2：多实例部署时，两个节点同时跑 `ClickOutboxRelay` 定时扫表，怎么防重复拉取同一批数据？如果一个实例领完数据刚发完 MQ、还没来得及把 DB 改成 `SENT` 就宕机了怎么办？**
  - **高分答法**：分两层兜底：
    1. **发送端互斥与租约回收**：`lf_outbox` 在 V23 加了 `locked_until` 和 `(status, locked_until, id)` 索引。Relay 在短事务里用 `SELECT ... FOR UPDATE SKIP LOCKED` 认领到期 `PENDING` 或租约过期的 `PROCESSING` 行，用 **MySQL 数据库时钟 `DATE_ADD(NOW(), ...)`** 续租（避免多机时钟漂移）后立即提交释放锁，在事务外发 MQ，且单轮最多连续排空 20 批消除吞吐天花板；实例崩溃后，60 秒租约到期会自动被存活节点接管重投。
    2. **投递确认与消费端幂等**：发布端必须同时收齐 Publisher Confirm ACK 且没触发 Mandatory Return（路由失败退回）才按 `WHERE id=? AND status='PROCESSING'` 标 `SENT`。至于“发完 MQ 没改完 DB 就挂”导致的重复投递，靠消费端在同一事务里先插 `lf_consumed_event(UNIQUE event_id)` 拦截重复，保证**至少一次投递 + 精确一次聚合**。我在 CI 里专门写了 `dual-relay` 演练模拟过这个故障。
- **L3（扩容压力测试）：点击量到每天几千万条，`lf_click_log` 和 `lf_outbox` 怎么扛？**
  - **高分答法**：① **热路径关闭同步明细写**：我已内置开关 `LINKFORGE_SYNC_CLICK_ENABLED=false`，只写 Outbox、明细改由消费端异步攒批落库（Linux 实测吞吐立涨）；② **清理与分区**：已投递 `SENT` 行已有 `SentRowCleanup` 按 7 天自动分批清理，避免 Outbox 膨胀；`lf_click_log` 按 `clicked_at` 做月/周分区，超期冷数据归档对象存储；③ **分析存储解耦**：千万级以上多维 OLAP 统计不再压在 MySQL，消费端直接分流进 ClickHouse/Doris，MySQL 只保留交易级元数据与短期明细。

---

### 切入点 3：并发控制、锁与幂等设计

- **L1：怎么防止两个运营同时修改同一条短链，或者一个人改标题时把另一个人刚刚停用的短链又重新上线了？**
  - **高分答法**：两道防线：第一，`PATCH /api/links/{code}` 严格做**部分更新**，只改请求体显式传的字段，绝不整行覆写状态；第二，替换路由规则和回滚引入 `expectedVersion` **乐观锁**，更新 SQL 带 `WHERE id = ? AND link_version = ?`，版本号过期直接返回 `409 Conflict` 并附带 `currentVersion`，前端提示刷新。
- **L2：单条建链幂等为什么后来从 Redis 改成了 MySQL 同事务？怎么防止客户端拿同一个 `Idempotency-Key` 改了参数重发？**
  - **高分答法**：如果幂等键只存 Redis，会出现“MySQL 建链已提交但写 Redis 失败”或“Redis 停服/淘汰导致重试创建两条短链”的裂脑；V21 把 `lf_create_idempotency` 放进建链同一个 MySQL 事务里，要么一起成功要么一起回滚，哪怕 Redis 停服也能稳定重放原响应。防参数篡改靠**全量请求指纹**（涵盖所有业务字段 + 用独立 Pepper 做 HMAC 的密码指纹，绝不存明文密码），同键同指纹 24 小时内重放，同键异指纹直接返回 `409 IDEMPOTENCY_KEY_REUSED`。
- **L3：你在安全模块里还用到了哪些数据库行锁？为什么不用分布式锁？**
  - **高分答法**：三处核心状态一致性都直接用了目标行上的 `SELECT ... FOR UPDATE`，因为数据就在同一个 MySQL 库里，行锁强一致且无 Redis 分布式锁的续期/主从切换丢锁隐患：① **登录到建会话 TOCTOU 收口**：慢速 BCrypt 验密后，建会话前锁用户行二次核对活跃状态、`token_version` 和 `password_hash`，防止验密瞬间发生并发 `logout-all` 或改密却仍签出新 Refresh Token；② **会话吊销与 Refresh 轮换串行化**：同锁用户行并原子自增 `token_version`，杜绝并发刷新复活已吊销会话；③ **保护租户最后一名 `ADMIN`**：降级/删除成员事务第一条先锁租户行再当前读统计活跃管理员数，防止两名管理员并发互降把租户锁死。

---

### 切入点 4：限流、安全防护与 SSRF

- **L1：限流为什么选 Redis ZSET + Lua 滑动窗口日志，而不是更省内存的固定窗口或令牌桶？**
  - **高分答法**：固定窗口有临界突刺（两窗交界瞬间放过 2 倍流量），令牌桶写 Lua 需维护令牌数+时间戳且很难给 429 精确算 `Retry-After`。我的登录、注册、跳转都是分钟级/10 分钟级入口，窗口内上限可控（5~300），ZSET 内存上界很小；脚本里直接取 **Redis `TIME`** 消除多实例 JVM 时钟漂移，仅放行请求写成员，429 直接算最早记录过期时间返回精准 `Retry-After`。而 API Key 的**自然日配额**（单日上万次）如果用 ZSET 内存太大，就专门换成了原子 `fixed_window.lua`（单脚本 `INCR` + `TTL == -1` 自愈），按业务需求分层选型。
- **L2：Webhook 的 DNS Rebinding SSRF 攻击是什么？为什么光在保存 URL 时校验一下 IP 不够？**
  - **高分答法**：攻击者把域名 TTL 设为 0：保存校验（或发请求前预检）第一次 DNS 解析返回公网 IP 放行，毫秒后 HTTP 客户端真正建连做第二次 DNS 解析时，攻击者把记录切回 `127.0.0.1` 或云元数据 `169.254.169.254`，就绕过了预检（典型的 TOCTOU）。我的解法是用 **Apache HttpClient 5 + 自定义 `DnsResolver`（`PinnedHttpSender`）**：每次出站只做一次 DNS 解析，校验全部解析结果拒绝私网/环回/链路本地/CGNAT/ULA 及 SIIT/NAT64/Teredo 等 6 类 IPv6 保留段（兼容 `[...]` IPv6 字面量）后，把合法 IP 集合直接钉死给底层 Socket 连接，同时保留原 Host 头和 TLS SNI/证书域名校验，并彻底禁止跟随 HTTP 30x 重定向。
- **L3：如果密码短链遭遇恶意爆破，或者攻击者伪造 `X-Forwarded-For` 绕过限流怎么办？**
  - **高分答法**：密码短链 `unlock` 接口严格坚持**先两级限流（同 IP+短码 5 次/5 分钟、同码总量 50 次/5 分钟）再执行 BCrypt 校验**，因为 BCrypt 单次几十毫秒，先算哈希会被打成 CPU DoS。防 XFF 绕过则是默认 `trustXff=false` 直接信 socket 对端 IP；开启时严格取 `X-Forwarded-For` **最右侧**（最近一层可信反代追加的，而非客户端伪造的最左侧），并用 Guava `InetAddresses` 无 DNS 校验 IP 字面量且长度钳制在 64 字符内，非法则直接回退 `remoteAddr`。

---

### 切入点 5：压测成绩、工程取舍与反问面试官

- **压测为什么是 293 / 231 req/s，而不是网上常见项目动辄吹的“几万 QPS”？**
  - **高分答法（极度加分）**：这是在 GitHub Actions Linux 容器严格限额 **2 CPU / 1 GiB 内存、并发 10、全链路真实 MySQL + Redis + RabbitMQ 且逐请求校验 302 和 Location** 下跑出的诚实基准；并且 GET 路径包含了每请求一次同步写 MySQL 点击明细和 Outbox 事务。我故意不脱离机器规格报“万级 QPS”，更有意义的是**同机同负载下的相对优化验证**——引入不可变快照 L1 后，快照表查库从 `254` 降到 **`0`**，吞吐比未做版本化前还反超了 `3.5%–5.3%`。
- **为什么没用 Spring Cloud 做微服务，或者上 ShardingSphere 分库分表？**
  - **高分答法**：按当前投放与分析体量，模块化单体 + 无状态多实例水平扩展是工程 ROI 最高的形态。我先把服务内部按高内聚拆清了边界（`ShortLinkCrudService` / `RedirectResolutionService` / `LinkRoutingVersionService` / `LinkBulkImportService`），又用租约化 Relay 和 Redis 广播解决了多实例并发，避免过早引入微服务网络开销与分布式事务复杂度；等到真正出现租户隔离或读/写吞吐瓶颈时，这 4 个清晰模块可以直接沿边界拆出独立的跳转读服务与分析写服务。
- **面试尾声反问面试官（挑 1–2 个）**：
  1. “贵团队日常业务里，在缓存强一致和吞吐之间一般怎么定 SLO 和降级策略？”
  2. “如果我有幸加入实习，前期通常会从哪一类需求（比如核心链路优化、稳定性治理还是业务迭代）切入？”

---

## 四、面试遇卡壳或边界题的救场话术

- **遇到确实没做的功能（如 GeoIP、分库分表、出口代理）**：
  > “这块在 LinkForge 当前版本里我明确划在 Non-Goals 里没有过度实现，但如果线上要补，我的设计思路是……”（先诚实定边界，再给落地思路，绝不编造“我做过”。）
- **遇到细节记不清（如某个具体配置默认值）**：
  > “这个参数的默认毫秒数我不敢乱报，大概在秒级/分钟级，核心是通过 `LinkForgeProperties` 外部化配置并在 `application.yml` 设了安全兜底，逻辑上它是为了控制……”
- **遇到面试官质疑某个设计不够极致**：
  > “您指出的点很准确，在更高并发下确实会成为瓶颈。我当时权衡的是 [A] 和 [B]（比如强实时停用 vs 延迟），在当前量级选择了 [A]；如果要往下一阶段演进，我会通过 [具体方案] 来解掉这个瓶颈。”

---

<details>
<summary>附录：如终面/主管面要求共享屏幕演示（可选快速脚本）</summary>

### 演示前 30 秒检查
- `docker compose ps` 中 `mysql` / `redis` / `rabbitmq` 均为 `healthy`
- 已 `mvn -q -DskipTests package` 并导入 `.env` 启动 `java -jar target/linkforge-3.1.0.jar`（监听 `8080`）
- 浏览器打开 `http://localhost:8080/`（单文件控制台）展示一条链 `v1 → v5`：**规则草稿预览 → 发布 v2 → 另一标签页停用 v3 → 旧页提交触发 409 → 启用 v4 + 回滚 v1 规则生成 v5 → 查看按版本归因统计**。

### 一键命令行脚本（Bash / Git Bash）

```bash
set -a && source .env && set +a
curl -s http://localhost:8080/actuator/health
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"tenantName":"'"${LINKFORGE_BOOTSTRAP_TENANT:-demo}"'","username":"'"${LINKFORGE_BOOTSTRAP_USERNAME:-admin}"'","password":"'"${LINKFORGE_BOOTSTRAP_PASSWORD}"'"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["token"])')

# 建 A/B 权重链并验证 302 跳转与变体统计
AB_CODE=$(curl -s -X POST http://localhost:8080/api/links \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"originalUrl":"https://example.com/default","variants":[{"key":"a","url":"https://example.com/a","weight":1},{"key":"b","url":"https://example.com/b","weight":3}]}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["code"])')
for i in 1 2 3 4 5 6; do curl -s -D - -o /dev/null "http://localhost:8080/r/$AB_CODE" | grep -i '^Location:'; done
sleep 4
curl -s -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/links/$AB_CODE/stats/breakdown?dim=variant"
```

### 故障演练口播或实跑
- `bash scripts/fault-drill.sh`（独立 `8083` 端口）：验证 Redis 停服、Webhook 5xx 重试、MySQL 只读下主链路 302 依然可用（终行 `FAULT DRILL OK`）。

</details>
