# LinkForge 简历条目（春招粘贴稿 · v3.0.0 冻结 · 2026-11-08）

> **对齐**：产品祖先 `3f545cc`。本文按冻结后的能力写。文档和版本号不是新功能。
>
> **版本**：`pom.xml` 是 **3.0.0**。OpenAPI `info.version` 跟 build-info，不另写一套。tag `v2.0.0`（2026-10-25，211 例）是上一版。C1–C5 和 2026-11 的批次没有单独的 v2.1，全部收在 3.0.0。简历写 3.0.0。
>
> **数字纪律**：测试只报 **508 = 226 UT + 280 IT + 2 tz**（surefire 226 + failsafe 280 + `webhook-tz-it` 独立 fork 2）。Flyway **V1–V15**。压测只引用 [`docs/bench.md`](bench.md) 的 **Windows 历史窗**（2026-10-24，`df904f8`，固定窗口限流时期），**不是 3.0.0 的成绩，也不是 Linux 性能；B10 仍未跑**，本文不发明新 QPS。不写未实测的词（令牌桶 / 漏桶 / 万级 QPS）。**不做 Geo**。每条 bullet 都能指到测试、`scripts/fault-drill.sh` 或指标。

## 2027 春招投递短版

已选定 4–6 周开发路线。T11 对应四周现场案例，T15 对应完整作品；后续依据验收记录填写个人成果。[项目开发任务书](source-learning/2027-spring-review/development-plan.md)

**LinkForge｜多租户短链投放与点击分析**　Java / Spring Boot / MySQL / Redis / RabbitMQ

- **项目栏可用。** 支持团队管理短链、按设备和时间筛选目标并加权跳转。符合统计条件的访问可在同一事务写入点击明细和 Outbox，消费端按事件 ID 去重并更新日汇总、分组统计。
- **亲自复现并能演示后可用。** “定位短链并发更新问题，用两个受控 HTTP 请求复现编辑标题覆盖停用状态；以数据库状态和访客实际 302 响应验证影响。”面试可从一个具体用户操作讲到整实体回写和缓存生效边界。
- **主案例交付后再替换为成果句。** “为投放规则实现带版本的并发发布与只读预览，覆盖跨午夜匹配、候选回退和编辑冲突；在双实例下测量停用生效时间。”填入本人提交号、测试记录和实测时间后再投递。侧重数据平台时，改写为本人完成的退回重试、唯一消费和分桶对账结果。

项目原有能力、历史测试数和个人工作量分别说明。投递时选项目描述加两条本人可举证的工作即可。[定稿与优先级](source-learning/2027-spring-review/decision-report.md) · [实验和提交实例](source-learning/2027-spring-review/round-3.md)

## v3.0.0 冻结版素材库

**LinkForge｜多租户短链与点击分析** · 个人项目 · 自研骨架（不是开源短链换皮）

技术栈：Spring Boot 3.3.5 / Java 17 / MyBatis-Plus / MySQL 8 / Redis 7 / RabbitMQ 3.13 / Flyway V1–V15 / Testcontainers / Prometheus + Grafana

### 项目描述

自研多租户短链，公开访问走 **302**。读路径是限流 → Bloom → 空值缓存 → Caffeine L1 + Redis L2 → singleflight，**每次仍读库行**。点击明细和 outbox 同一事务落库，热路径不发 MQ。

**v3.0.0 功能冻结**（2026-11-08，萧北确认）。会话是 access 1 小时加 refresh 轮换，重用超宽限就撤掉整族。租户用邀请加入，角色是 ADMIN / MEMBER，最后一名 ADMIN 不能被并发降掉。管理员重置会强制改密，并在同一事务里撤销该成员全部 API Key。链接可带标签；variant 用 `matchRule` 按设备、语言、时间窗收窄后再抽签。A/B 报告只在配置稳定、且没有条件路由时给拟合，否则返回 `NOT_APPLICABLE`。创建幂等的指纹含访问密码的 HMAC，同 key 换密码是 409。Webhook 聚合在单事务里分配单调 `flush_seq`。控制台有强制改密页和邀请接受，没有成员管理页。

测试 **508**。独立复审对祖先 `3f545cc` 判 **PASS_WITH_NITS**，Gate M1–M8 通过。三件披露照实说：浏览器没有手点过控制台；CSV 导入的进程崩溃不宣称恰好一次；`DimBreakdownIT` 历史上偶发不稳。压测数字仍是 Windows 历史窗。Geo 不做。开放面还有 API Key、点击 Webhook、QR + UTM、A/B 权重和批量 CSV。Webhook 出站一次解析、全部地址校验、只连已校验地址。Redis 宕、点击写库失败、Webhook 5xx 都不挡 302。

### 职责与结果

- **多租户短链与鉴权**：JWT 登录；跨用户访问一律 **404**（集成测试钉住，不靠 403 泄露「码存在」）。注册创办人与 bootstrap 用户是租户 **ADMIN**（`lf_user.tenant_role`）。分钟级限流是 **Redis ZSET + Lua 滑动窗口日志**：用 Redis `TIME` 避免多实例时钟漂移，只有放行的请求占名额，429 都带 `Retry-After`；Redis 故障 **fail-open** 且有指标。短码唯一索引兜住并发创建，短码区分大小写，保留字挡住 `admin` 这类路径词。简历上写「滑窗」不写「令牌桶」。

- **链接面与数据面（解冻批次 3）**：链接标签（单列规范化存储、整词筛选）+ 关键词检索；A/B 之上加**动态路由**——variant 可带设备/语言/时间窗匹配规则（JSON、写时严格校验、读时容错降级），抽签前按请求特征收窄候选集、无命中回退全量，设备分类与统计分桶共用同一实现。**A/B 分布拟合诊断**：观测分布对配置权重做卡方拟合优度检验（Wilson 区间、p 值手写 Lanczos/级数/连分数实现并对表验证），定位抽签管线失真——明确不冒充转化分析；S/N 波再加**适用性门**：带条件路由、或配置在报告窗口内变更过的链，报告直接返回 `NOT_APPLICABLE` + 理由码，不对失真分布硬给拟合结论。**幂等深化**：创建/导入的 `Idempotency-Key` 带请求指纹（同 key 异体 409）、重放预检前置于限流不烧配额。原始点击 CSV 导出（id 游标分批、10 万行截断标记）。恶意域名从手工名单扩展为可选 **URLhaus feed 定时同步**：落库 + 内存快照判定，逐请求零外呼，默认关。

- **会话与团队协作（解冻批次 2）**：会话从「24h JWT 无撤销」重构为 access 1h + refresh 30 天：服务端只存 refresh 的 SHA-256，family 链轮换、已轮换 token 超宽限重用即判泄露整链撤销；`token_version` + 过滤器每请求回查用户行，禁用/删除/改密让旧凭据下一请求失效；登录双桶限流（IP + 账号）且失败路径恒走一次 BCrypt，时序不泄露账号存在性。多租户从「隔离标签」落成真实协作：链接承载型邀请（单次、7 天、只存哈希、四种失败同一 401 防枚举，建号与认领同事务）、**ADMIN / MEMBER** 两级成员管理、最后 ADMIN 护栏（租户行 `SELECT ... FOR UPDATE` 串行化并发互降）、无邮箱条件下管理员重置 + 强制改密拦截找回密码。**外部审计修复波**再收三处：refresh 轮换与全部撤销路径同锁原子（并发撤销后不再复活会话）、最后 ADMIN 护栏改「锁为事务首句 + 锁内当前读」（RR 旧快照不再击穿）、管理员重置同事务永久撤销该成员全部 API Key 且改密墙覆盖被撤 Key。

- **跳转读路径五层**：限流 → Bloom（从未出现过的码直接 404，不碰缓存和库）→ 空值缓存 → Caffeine L1 + Redis L2 → 同码并发 **singleflight**（领头读库、跟车共享、等待超时后退化成自己读）。坚持每请求读 DB 行，禁用/过期判定不被旧缓存遮蔽；另有行级 URL 校验，脏行不能借旧缓存放行。缓存 **写穿 + 延迟双删**，最终一致窗口收敛到约 1 秒；TTL 向上抖动，避免同批一起过期。**Bloom / L1 仍是进程内**（Guava / Caffeine，没有 RedisBloom，也没有分布式 L1）。C2 起跨实例靠 Redis pub/sub（`CacheBus`）：创建后广播 Bloom `put`，改链/启停/删除广播 L1 `invalidate`（订阅端跳过自己的 origin，只剔 L1，不碰 L2）；publish **fail-open**。Bloom 另有 24h 旁路 rebuild 和 ADMIN 手动触发，重建仍会装入已逻辑删除的码——经典 Bloom **不能删位**。L1/Bloom 指标是本进程计数，不是集群命中率。

- **点击统计（Transactional Outbox）**。默认合格 GET 在同一事务写明细与 Outbox，Relay 异步投递，消费者按 eventId 去重后更新日汇总及 device、referer_host、os、browser 等维度。关闭同步明细时，由消费者回填。可恢复范围从成功持久化的事件开始；第三轮实测发现，消息无法路由时发布器仍可能正常返回，修复及独立对账列入打磨计划。HEAD、符合过滤条件的预取与预览 bot 不记点击。[验证记录](source-learning/2027-spring-review/round-3.md)

- **物料与开放面（C1）**：QR 用 ZXing，码面永远是 `{public-base}/r/{code}`，扫出来仍走解锁、门禁和计数；短时分享链是 HMAC + `ROLE_QR_SHARE`，**没有** permitAll 的公开 PNG。建链/改链把 UTM **写时合并**进 `original_url`，跳转路径零改动，本服务的统计桶不含 utm。API Key 明文只在创建时出现一次，库存 SHA-256；分钟滑窗 + 自然日双配额。**USER / TENANT** 双 scope：TENANT 只有租户 ADMIN 的 JWT 能签发，读侧租户可见，写侧仍记创建者。点击 Webhook：HMAC-SHA256、时间窗 ±300s，secret 用 AES-256-GCM 落库；**PER_CLICK / AGGREGATE** 两种模式，聚合默认 60s 或 100 次封窗，单篇最多 500 条 link，续篇 `-partN`，迟到标 `late:true`，至少一次投递按 eventId 去重。聚合冲刷在单事务里分配每 endpoint 单调的 `flush_seq`，eventId 带上这个序号，不再因为撞车把增量吞掉。

- **A/B 权重分流 + 批量 CSV（C3）**：一码多目标，每链最多 10 条 variant（V10 `lf_link_variant`，key 区分大小写，weight 是正整数相对权重，不必凑满 100）。**门禁、密码、UTM 都在链层 `original_url` 上评估**；全部门禁通过之后才按权重抽签。有 variants 时，最终 `Location` **以抽签为准**，不把 L1/L2 里的默认 URL 当成跳转结果；没有 variants 时行为和旧链一致。点击按抽中的 key 进 `dim=variant` 桶，没有 variant 就不写这一维；`dim=geo` 仍是 400。批量导入 `POST /api/links/import` 是同步 multipart，最多 100 行，**部分成功**：失败行带文件行号和原因，成功行留下。行号从 1 计，表头是 1，第一条数据是 2。整次请求走专用 import 限流，计一次，不占创建配额；成功行和单链创建同一条 `doCreate`（C4 起建链和 variants **同一事务**，失败整单回滚）。Bloom put 和 L1 广播跟多实例对齐。解析器是自写的 RFC4180 风格，零新依赖。缺列、超行数、引号不闭合这类结构问题整单 400，一行都不写。导入**认** `Idempotency-Key`（C3 里「故意不认」的决定已推翻）：同 key 同文件的顺序重放返回第一次的结果，不重复建链；同 key 换文件是 409。同文件并发由 owner lease 挡住，回 `IN_PROGRESS`，行数不翻倍。进程在导入中途崩溃不覆盖，靠租约 TTL 过期后再跑，简历上不说「崩溃恰好一次」。创建接口的并发首创仍没有这把租约，不说「同 key 只执行一次」。

- **SSRF 钉死 + 故障演练（C4）+ 点击记账 fail-open（C5）**：保存和发送都会做目标校验，但以前发送时 JDK HttpClient 可能再解析一次 DNS，校验通过的名字会被换成私网地址。现在投递侧 **只解析一次 → 每个解析地址都过违规段校验 → 连接只落到这次校验过的地址**（Boot BOM 里的 httpclient5 + 自定义 DnsResolver）。Host、TLS SNI、证书校验仍按**原 hostname**；重定向不跟随。端口白名单和出口代理还没做。`scripts/fault-drill.sh` 三段：Redis 停服时跳转仍 302、创建幂等降级可观测、恢复后自愈并且 L2 能写回；Webhook 目标 5xx/超时会退避重试、最终 FAILED，不堵 302；MySQL 只读时写 API 失败，**GET `/r/{code}` 仍 302**。C5 的落点是 `resolveForGet` **调用点** catch `DataAccessException`：`recordClick` 的事务已经回滚才进 catch，没有「事务里吞异常再提交」；指标 `linkforge.click.record.failopen`（无 tag），`linkforge.redirects` 照常 +1。只读库下 GET 302 的 Compose 证据在 [`docs/progress.md`](progress.md) C5 章（实跑 tip `e0c567c`，2026-11-01：fault-drill **7** 行 PASS，无 SKIP）。口播收成一句：**主链路 302 不依赖 Redis、点击写库、Webhook 任何一侧写成功。**

- **安全边界（按做到的讲）**：密码短链存 BCrypt，**先两级限流再 BCrypt**，避免校验本身被打成 CPU DoS；解锁 cookie 是 HMAC，绑密码版本，改密后旧 cookie 立刻失效。域名名单门禁是 BLOCK/WARN，跳转时对行上的 URL 再查一次，名单变更对存量链立即生效；这是「开放重定向 + 本地名单」，不是外部信誉库。Webhook SSRF 拒环回、私网、元数据和 CGNAT/ULA；**DNS rebinding 已按上面的方式钉死**。还没做的：端口白名单、出口代理、Geo、自定义域名、ES。

- **压测定位（带时期，不当成当前成绩）**：wrk 写路径分解，数字来自 Windows 历史窗（2026-10-24，固定窗口时期，**早于当前 tip，B10 未跑**）。当时同步明细提交是吞吐支配项——关掉之后跳转 **13→276 QPS，P50 678→31ms（约 21 倍）**；预热后缓存命中率 100%、该段零回源；全链路错误率 0。health 基线约 888 QPS，只说明那次环境的框架底，不代表现在的 `/r` 。v2.0.0 之后的密码、域名门禁、滑窗 ZSET，以及 3.0.0 的路由和门禁，都在热路径上。3.0.0 没有新的 Linux 实测，口述时把 2026-10-24 说全。

- **工程化**：发布 tag `v2.0.0` 时 **211** 例；C5 冻结线 **319** 例 = 纯单测 **151** + Testcontainers 集成 **166** + 时区 fork **2**（Asia/Shanghai 钉住 Webhook 退避所用的 DB 时钟）。Flyway 停在 V1–V10，C5 没有新 migration。解冻三批后 **440** 例（199 + 239 + 2），外部审计修复波后 **472** 例（200 + 270 + 2），S/N 波后 **508** 例（226 + 280 + 2），Flyway 续到 **V15**（V11 刷新令牌/版本列，V12 邀请表，V13 标签/路由规则列，V14 恶意域名表，V15 聚合冲刷序列表）。`/actuator/prometheus` 用令牌守卫，令牌没配则 **fail-closed 401**。Grafana 看板自动 provision（P50/P95/P99、Outbox/Webhook 积压）；看板上的 SLO 阈值是 Demo 目标，不是生产承诺；L1/Bloom 面板标明本进程。prod profile 用来收紧暴露面。本地依赖是 Compose 的 MySQL / Redis / RabbitMQ。当前 jar 名是 `target/linkforge-3.0.0.jar`。上面的 211 / 319 / 440 / 472 是历史台阶；**现在报 508，版本报 3.0.0，迁移报到 V15**。

## 简历上不要加的句子

- 不写当前 Linux QPS，不写「万级」「高并发已压测通过」。被问到就说 Windows 历史窗 +「B10 没跑，3.0.0 没有新数字」。
- 不写 Geo、地区分流、自定义域名、已上云、集群 Bloom、出口代理已隔离。
- 不写 v2.1，也不把当前版本说成 2.0.0。版本栏是 **3.0.0**。`v2.0.0` 只作为 2026-10-25 的 tag。
- 不说浏览器手点过控制台，不说导入崩溃恰好一次，不说创建幂等在并发下只执行一次。
- 不把 backlog 里的登记项说成下一波正在做。没有萧北的明确指令就不开。
- 不把 `fault-drill` 的 SKIP 说成失败，也不把某次没跑脚本说成「我刚刚又跑绿了」。C5 手验是 progress 里那 7 行 PASS，日期停在 2026-11-01。

## 面试防线（一句话；展开话术在 [`demo-talk.md`](demo-talk.md)）

跳转判定能按这个顺序讲：限流 → Bloom → absent → L1/L2 → 行读 → 404/410 → BLOCK → 密码门 → WARN → 非人跳过 →（有 variants 才抽签）→ 302。下面每题都有书面取舍（README「诚实边界」+ `docs/progress.md` 决策表）：

| 被问到 | 先答这句 |
|--------|----------|
| 为什么是滑窗不是令牌桶 | 实现就是 ZSET + Lua + Redis `TIME`；没写令牌桶，简历上也不写。 |
| Outbox 和双写差在哪 | 默认明细和 Outbox 同事务。请求返回、交换机确认、消息进队、唯一消费分别观察。第三轮已复现交换机退回仍被发布器视作正常返回。 |
| Bloom 假阴/假阳 | 假阳落到缓存和库；假阴靠创建广播 `put`、24h rebuild、ADMIN 手动重建。位删不掉。 |
| L1 为什么 origin-skip | 本进程刚写过，订阅端跳过自己，只剔 L1。 |
| TENANT Key 谁能签发 | 只有租户 ADMIN 的 JWT；MEMBER 403。写仍记创建者，读按租户。 |
| 聚合 digest | 60s 或 100 次封窗；超 500 条续篇；迟到 `late:true`。 |
| UTM 为什么写时合并 | 跳转零改动，目标站自己的分析能看见；本服务维度桶不含 utm。 |
| 密码链为什么限流在 BCrypt 前 | BCrypt 几十毫秒，不限流会被打成 CPU DoS；IT 用「第 6 次正确密码仍 429」钉顺序。 |
| SSRF rebinding 怎么关、还缺什么 | 一次解析、全 IP 校验、DnsResolver 只返回已校验地址；缺端口白名单和出口代理。 |
| 为什么不用 JDK HttpClient 钉死 | Host 是受限头；连 IP 字面量时证书不好按原 hostname 校验。所以用 httpclient5，URI 仍是原域名。 |
| A/B 和缓存 | 门禁在链层；抽签在门禁之后；有 variants 时 Location 以抽签为准。 |
| 导入为什么同步、怎么部分成功 | 面试要当场看见行号；逐行 `doCreate`，一行坏不影响已经成功的行；结构错误整单 400。 |
| 点击记账失败会不会挡 302 | 不会。调用点 catch `DataAccessException`，打 `linkforge.click.record.failopen`，然后仍 302。 |
| Redis 宕了幂等怎么办 | L2 和幂等 fail-open。代价是宕的时候同一个 Idempotency-Key 可能重复建链；Redis 健康时合同不变。 |
| 为什么不做 ES / Geo / B10 | 3.0.0 已冻结。这三项在 backlog 里登记，没有新指令就不做。B10 的旧数字不是本版成绩。 |
| 现在是什么版本 | **3.0.0**，功能冻结。不说 v2.1，也不说还停在 2.0.0。 |
| A/B 什么时候拒绝拟合 | 条件路由、窗口内改过配置、配置史不可证、变体不足两条，都回 `NOT_APPLICABLE` 加理由码。 |
| 导入的幂等说到哪 | 同 key 同文件可以顺序重放。并发同文件不翻倍。崩溃中点不宣称恰好一次。 |
| 控制台有没有成员管理 | 没有。强制改密页和邀请接受有。浏览器没有手点，证据是 Node 合同和 HTTP 集成。 |
