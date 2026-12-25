# 02 · 短链跳转热链路：限流、布隆、三级缓存与 SingleFlight

> **返回总览**：[00-全景学习地图与128题映射.md](00-全景学习地图与128题映射.md) ｜ **上一章**：[01-架构全景、启动装配与Schema演进.md](01-架构全景、启动装配与Schema演进.md) ｜ **下一章**：[03-短链写入、幂等事务、版本化路由与A-B分流.md](03-短链写入、幂等事务、版本化路由与A-B分流.md)  
> **联动仓库产品文档**：[路由、缓存与版本一致性设计](../../architecture/redirect-and-versioning.md) ｜ [性能压测与同机对照](../../benchmarks/redirect-benchmark.md)  
> **本章串联基础题**：`Redis-01/02/03/04/09/10/14/15/16/17/18` · `JUC-04/05/06/07/10/12` · `MySQL-05/16/19` · `Net-01/04/05/06` · `Dist-01/02/05/07/08/09/10/12`

---

## 一、跳转热路径全景图

![302 跳转热路径：五重防线与不可变快照](diagrams/02-redirect-hot-path.svg)

> **交互原图**（点击各步骤查看对应源码行号与异常分支详解）：[02-redirect-hot-path.html](diagrams/02-redirect-hot-path.html)

短链平台是典型的 **极度读多写少（读写比常达 100:1 以上）** 系统。访客点击短链 `GET /r/{code}`（或监控探活 `HEAD /r/{code}`）时，请求从 [RedirectController.java](../../../src/main/java/com/linkforge/link/controller/RedirectController.java) 进入 [RedirectResolutionService.java](../../../src/main/java/com/linkforge/link/service/RedirectResolutionService.java)，依次穿越 **5 道工程防线**。

### 为什么必须返回 `302` + `Cache-Control: no-store` 而不是 `301`？（联动 `Net-04/05`、`Dist-05`）
- `301 Moved Permanently` 会被浏览器长期本地缓存，后续点击根本不再发往 LinkForge，导致**点击统计失真、A/B 分流失效、短链停用/改目标/加密码全部无法生效**。
- 因此 LinkForge 统一返回 **`302 Found`** 并在 `RedirectController.render()` 中显式附加 `Cache-Control: no-store`，确保每次跳转都受控于服务端实时状态与动态路由。

---

## 二、逐层拆解五重防线（源码坐标 + 基础原理）

### 第一关：Redis ZSET + Lua 滑动窗口限流（联动 `Redis-02/03/09/10/14`、`Dist-02/10/12`、`Net-06`、`JUC-12`）

- **源码坐标**：[RedisRateLimiter.java](../../../src/main/java/com/linkforge/common/ratelimit/RedisRateLimiter.java)、[sliding_window.lua](../../../src/main/resources/redis/sliding_window.lua)、[ClientIps.java](../../../src/main/java/com/linkforge/common/util/ClientIps.java)
- **为什么用 Redis ZSET 滑动窗口而不是固定窗口？**
  - 固定窗口存在“跨分钟边界 2 倍流量突刺”；滑动窗口日志把每次放行时间戳作为 score 写入 ZSET，执行 `ZREMRANGEBYSCORE` 清理过期条目后看 `ZCARD < max`，彻底消除边界突刺（`Dist-10`）。
- **4 个极容易被面试官深挖的源码亮点**：
  1. **用 Redis `TIME` 当统一时钟（`Dist-02`）**：Lua 脚本首行调用 `redis.call('TIME')`（微秒级），**绝不信任多实例 JVM 传来的 `System.currentTimeMillis()`**，消除集群节点时钟漂移导致的限流窗口错乱。
  2. **拒绝请求不占位 + 精确 `Retry-After`（`Net-04`）**：仅 `n < max` 时才 `ZADD`；超限时查 `ZRANGE 0 0 WITHSCORES` 最老一条记录，精确算出还需要等待多少秒返回 HTTP `429` + `Retry-After` 头，防止被拒请求把正常用户永久锁死。
  3. **单 Key 设计天然兼容 Redis Cluster（`Redis-14`）**：整个脚本只操作 `KEYS[1]`，无跨槽风险。
  4. **类加载器踩坑复盘（`JUC-12`）**：[RedisRateLimiter.java](../../../src/main/java/com/linkforge/common/ratelimit/RedisRateLimiter.java#L31-L49) 在静态初始化时直接通过 `RedisRateLimiter.class.getResourceAsStream()` 把 Lua 文本读入内存，而不是用 `setLocation()` 延迟加载——因为测试/多上下文环境中，请求线程的 TCCL（线程上下文类加载器）可能指向已被销毁的 Tomcat 实例，导致运行时读取脚本抛异常并触发 Fail-Open 使限流静默关闭！
  5. **显式 Fail-Open + 指标可见（`Dist-12`）**：Redis 异常时放行请求，但必递增 `linkforge.ratelimit.failopen{reason=...}`，杜绝“静默失效无人知晓”。

### 第二关：进程内 Guava Bloom 过滤器防穿透（联动 `Redis-04/15`、`JUC-04/05/07`、`Spring-02`、`Net-15`）

- **源码坐标**：[CodeBloomFilter.java](../../../src/main/java/com/linkforge/link/support/CodeBloomFilter.java)、[CacheBus.java](../../../src/main/java/com/linkforge/link/support/CacheBus.java)、[BloomAdminController.java](../../../src/main/java/com/linkforge/link/controller/BloomAdminController.java)
- **为什么选进程内 Guava Bloom 而不引入 RedisBloom？**
  - 零额外 Redis 模块依赖、读路径纳秒级内存哈希判断、连 Redis 网络 RTT 都省了；跨实例通过 `CacheBus` 的 Redis Pub/Sub 频道 `linkforge:bloom:put` 实时广播新短码，辅以每 24 小时全量重建对齐。
- **核心硬核实现——双缓冲原子重建 + 无锁 `rebuildStaging`（防重建期假阴性 404！）**：
  - 传统做法在重建期间直接替换空过滤器或阻塞读写都会出事故。LinkForge 的做法极其精妙（见 `CodeBloomFilter.java#L145-L248`）：
    1. `AtomicBoolean rebuilding.compareAndSet(false, true)`（`JUC-05`）确保单机同时只有一个重建任务，并发手动触发直接返 `409`；
    2. 先创建 `Set<String> staging = ConcurrentHashMap.newKeySet()`（`JUC-07`）并赋给 `volatile rebuildStaging`，**再**扫库 `selectAllCodes()` 灌注到局部变量 `fresh`；
    3. 重建期间所有并发 `put(code)` 同时写入旧 `filter` 与 `staging`；
    4. 扫库完毕后先回放 `staging` 到 `fresh`，再通过一次 `volatile` 写（`JUC-04`）原子切换 `filter = fresh`，切换后再回放两次 `staging` 并置空 `rebuildStaging`；
    5. 读侧 `mightContain(code)` 若命中 `false` 还会顺带复查 `rebuildStaging`，彻底消灭竞态窗口的假阴性；若扫库失败，旧 `filter` 纹丝不动！
- **运维安全边界（`Net-10/15`、`Dist-12`）**：手动重建接口 `POST /api/admin/bloom/rebuild` 除租户 `ADMIN` JWT 外，必须额外校验 `X-Admin-Token` 与 `LINKFORGE_ADMIN_OPS_TOKEN`（`MessageDigest.isEqual` 常量时间比对，未配置时 **Fail-Closed 返 `403`**），防止普通租户管理员触发全表扫描 DoS。

### 第三关：Caffeine L1 提示 + Redis 空值缓存（联动 `Redis-09/15/17/18`、`Dist-07/08`）

- **源码坐标**：[UrlLocalCache.java](../../../src/main/java/com/linkforge/link/support/UrlLocalCache.java)、[RedirectResolutionService.java](../../../src/main/java/com/linkforge/link/service/RedirectResolutionService.java#L188-L235)
- **协同逻辑**：
  1. 热短码先查进程内 Caffeine `UrlLocalCache`（默认有界上限 `10,000`、`expireAfterWrite`、`CacheBus` 广播失效）：命中时直接跳过 Redis 空值缓存探针与后置 L2 同步，把热路径 Redis RTT 降到最低；
  2. L1 未命中时查 Redis 空值标记 `linkforge:absent:{code}`（带随机抖动 TTL 防雪崩）：拦截 Bloom 误判（约 1% FPP）和已逻辑删除的短码，避免反复穿透 MySQL。

### 第四关：MySQL 主库 `uk_code` 权威行读与门禁判定（联动 `MySQL-05/16/19`、`Dist-01`）

- **为什么已经有了 L1/L2 缓存，热路径仍然保留了一次 MySQL 主库 `uk_code` 行读？**（这是面试最容易被追问的架构权衡！）
  - **强一致安全契约**：在多租户投放平台里，运营点击“紧急停用违规短链”“修改访问密码”“到期失效”或“回滚路由版本”后，**下一毫秒的新请求必须立刻生效**。如果纯信缓存不回源，就会在缓存 TTL 或 Pub/Sub 抖动窗口内继续放行违规链接或旧版本！
  - `ShortLinkRowLoader.load(code)` 通过唯一索引 `uk_code` 做单行点查（InnoDB Buffer Pool 命中时仅百微秒级），拿到实时 `status`、`expire_at`、`access_password_hash`、`link_version` 与 `original_url`。
  - 紧接着依严格优先级执行门禁：`域名 BLOCK (403)` → `密码锁 Cookie (200/401)` → `域名 WARN (200)`（详见第 04 章）。
  - *（注：如果发现 L1 有缓存但库里已删，会自动 `urlLocalCache.invalidate(code)` 自愈并写 `absent` 缓存！）*

### 第五关：不可变版本快照缓存 `RoutingSnapshotCache` + `SingleFlight`（联动 `Redis-16/17`、`JUC-06/07`、`Dist-07/08/09`）

- **源码坐标**：[RoutingSnapshotCache.java](../../../src/main/java/com/linkforge/link/support/RoutingSnapshotCache.java)、[SingleFlight.java](../../../src/main/java/com/linkforge/link/support/SingleFlight.java)、[RedirectResolutionService.java](../../../src/main/java/com/linkforge/link/service/RedirectResolutionService.java#L274-L294)
- **为什么这是 LinkForge 最具代表性的性能优化（P0 优化实测归零）？**
  - **痛点**：早期版本每次跳转拿到 `link_version` 后，都要再查一次 `lf_link_version` 表解析路由变体快照（每 500 次热跳转产生 **217–254 次** `lf_link_version` SELECT）。
  - **洞察**：`lf_link_version` 中的 `(linkId, linkVersion)` 是**只追加、永不原地修改的不可变快照（Immutable Snapshot）**！任何更新或回滚都会把 `link_version` 递增为 `N+1`。
  - **解法**：把 `(linkId, linkVersion)` 直接作为 Caffeine `RoutingSnapshotCache` 的 Key（有界上限 `10,000`、`expireAfterAccess = 10m`）！因为 Key 自带版本号，**天然不存在脏读，彻底不需要任何跨实例缓存失效广播或延迟双删**！
  - **Linux 同机实测收益**（见 [redirect-benchmark.md](../../benchmarks/redirect-benchmark.md)）：2 CPU / 1 GiB 容器下，每 500 次热跳转的 `lf_link_version` 查询从 `217–254` 次骤降至 **`0 [0, 0]`**，HEAD 吞吐 `+4.6%`（`293.20 req/s`，P95 `64.47ms`），GET 吞吐 `+5.3%`（`231.34 req/s`，P95 `72.59ms`）。
- **冷未命中防击穿——进程内 `SingleFlight` 源码级细节（`JUC-06/07`）**：
  - 某新版本刚发布瞬间，若 200 个并发请求同时冷未命中，按 `flightKey = code + ":" + linkVersion` 合并为 **1 次 DB 回源**：
  - **为什么刻意用 `inFlight.putIfAbsent(key, mine)` 而绝对不用 `computeIfAbsent`？**
    - JDK 8+ `ConcurrentHashMap.computeIfAbsent` 会**在执行 lambda 回调期间一直锁住哈希桶头节点**！如果回源查 MySQL 耗时 200ms，所有哈希碰撞到同一个桶的其他完全无关的短码都会被连坐阻塞！（联动 `JUC-07`）
  - **为什么清理用双参 `inFlight.remove(key, mine)`？** 防止超时或慢 leader 结束时误删后来者新发起的 flight。
  - **为什么跟随者 `existing.get(500ms)` 超时后降级独立回源，且 leader 捕获 `Throwable`？** 防止慢 leader 拖死所有跟随者，同时如果 leader 抛出 `Error`/`RuntimeException`，立即 `mine.completeExceptionally(ex)` 唤醒全部等待线程，绝不永久挂死！

---

## 三、热路径末尾：非人点击过滤与 Fail-Open 记账（预告第 05 章）

选定最终目标 URL 后（若为多变体还会对最终目标复查一次域名门禁），`RedirectResolutionService.resolveRedirect()` 会：
1. 调用 `clickFilter.classify(request)` 过滤 `HEAD`、浏览器预取头（`Sec-Purpose: prefetch` 等）与 21 种预览 Bot——照常返回 302，但跳过写库与 Webhook；
2. 普通 GET 在独立事务 Bean `clickRecordService.recordClick()` 中同事务写明细与 Outbox；
3. **关键**：`catch (DataAccessException ex)` 写在 `@Transactional` 方法**外部**（`Spring-05`），确保数据库写故障时事务干净回滚无半提交，递增 `linkforge.click.record.failopen` 后**照常返回 302 跳转**（`Dist-12` Fail-Open）！

---

## 四、面试怎么讲与自检清单

### 30 秒口述版
> LinkForge 的 302 跳转热路径设计了五重防线：入口先用 Redis ZSET + Lua 滑动窗口按可信 IP 限流（基于 Redis `TIME` 防漂移，异常 Fail-Open）；接着由进程内 Guava Bloom 过滤器拦截不存在短码（采用双缓冲 + `rebuildStaging` 原子重建消除重建期假阴性）；L1 未命中再过 Redis 空值缓存；随后做一次 MySQL 主库 `uk_code` 权威行读保证停用、改密和版本切换零延迟生效；最后通过不可变键 `(linkId, linkVersion)` 的 Caffeine 快照缓存配合进程内 `SingleFlight`（`putIfAbsent` 避桶锁）完成动态路由抽签，把热点快照回源压到 0 次，并以 Fail-Open 方式异步记账返回 `302 no-store`。

### 高频连环追问（3 题）
1. **每次跳转都回查一次 MySQL `uk_code` 主行，流量涨 100 倍 MySQL 扛得住吗？怎么演进？**
   - 答：当前定位是强一致优先（停用/改密零窗口泄露），1 次主键/唯一索引热行读在 Buffer Pool 命中下极快；如果流量涨 100 倍需要全缓存化，可以把 `ShortLink` 元数据也下沉到 Redis + Caffeine L1，只把“强制立即停用/改密”走 Pub/Sub 广播 + 短 TTL（如 3–5 秒）换取 10x–50x 读吞吐，这是典型的 **CAP/PACELC 延迟与一致性权衡**（`Dist-01`）。
2. **`SingleFlight` 为什么不用 `ConcurrentHashMap.computeIfAbsent`，而且为什么跨多实例不上分布式锁？**
   - 答：① `computeIfAbsent` 在执行回源 DB 期间会锁住整个 CHM 桶头节点，阻塞同桶无关短码，所以必须用无锁 `putIfAbsent(key, new CompletableFuture<>())` 抢 leader；② 多实例场景下，10 个节点各自发 1 次回源总共才 10 次查询，MySQL 轻松承受；若硬上 Redis 分布式锁，反而引入跨机锁竞争和锁释放后的二次串行回源，得不偿失。
3. **如果 Redis 整个挂了，你的 302 跳转还能正常用吗？**
   - 答：能！限流（`RedisRateLimiter`）、空值探针、L2 缓存同步与 `CacheBus` 全部是显式 **Fail-Open** 设计，且每一个降级点都有独立的 Micrometer counter（`linkforge.ratelimit.failopen` / `linkforge.cache.failopen`）；此时流量直达进程内 Bloom + Caffeine L1 + MySQL，302 跳转主链路照常可用（CI 有真实故障演练覆盖）。

### 源码自检清单
- [ ] 阅读 [sliding_window.lua](../../../src/main/resources/redis/sliding_window.lua)，能默写出 `TIME` → `ZREMRANGEBYSCORE` → `ZCARD` → `ZADD` → `ZRANGE 0 0` 算出 `retry_ms` 的逻辑。
- [ ] 阅读 [CodeBloomFilter.java](../../../src/main/java/com/linkforge/link/support/CodeBloomFilter.java#L145-L248)，能画出重建期 `rebuildStaging` 如何防止并发新建短码漏标。
- [ ] 阅读 [SingleFlight.java](../../../src/main/java/com/linkforge/link/support/SingleFlight.java#L57-L98)，能解释为什么 `catch (Throwable)` 而不是只抓 `Exception`。
