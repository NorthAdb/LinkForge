# 08 · Webhook 加密、聚合缓冲与 SSRF / DNS Rebinding 钉死

> **返回总览**：[00-全景学习地图与128题映射.md](00-全景学习地图与128题映射.md) ｜ **上一章**：[07-多租户认证授权：双Token轮换、RBAC护栏与API-Key.md](07-多租户认证授权：双Token轮换、RBAC护栏与API-Key.md) ｜ **下一章**：[09-可观测性、压测调优、并发排查与CI混沌演练.md](09-可观测性、压测调优、并发排查与CI混沌演练.md)  
> **联动仓库产品文档**：[安全、鉴权与门禁设计](../../architecture/security-and-auth.md) ｜ [点击统计与 Outbox 管道](../../architecture/click-outbox-pipeline.md) ｜ [REST API 参考](../../reference/api-reference.md)  
> **本章串联基础题**：`Net-02/03/07/08/09/10/11/12/17` · `Spring-02/06` · `JUC-01/05/06/09` · `MySQL-15` · `MQ-07` · `Dist-02/06/11/12`

---

## 一、Webhook 聚合封窗与 SSRF 钉死出站时序

![Webhook 聚合封窗、并发投递与 SSRF 钉死时序](diagrams/06-webhook-aggregate-and-ssrf-pinning.svg)

> **交互原图**（点击各阶段查看对应加密、聚合与防重绑定源码坐标）：[06-webhook-aggregate-and-ssrf-pinning.html](diagrams/06-webhook-aggregate-and-ssrf-pinning.html)

Webhook 模块往往最能体现后端开发者的**真实工程老练度**——因为一旦让用户填一个 URL 让你的服务器主动发起 HTTP POST，你就同时面对四大生产级难题：**密钥加密落库、高并发点击洪峰打爆下游、慢下游拖垮其他租户（队头阻塞），以及极高危的 SSRF / DNS Rebinding 内网渗透**。LinkForge 把这四关全部做到教科书级别。

---

## 二、单租户端点管理、AES-256-GCM 静态加密与防重放签名（联动 `Net-10/11/12`）

- **源码坐标**：[WebhookController.java](../../../src/main/java/com/linkforge/webhook/controller/WebhookController.java)、[WebhookService.java](../../../src/main/java/com/linkforge/webhook/service/WebhookService.java)、[WebhookSecretCipher.java](../../../src/main/java/com/linkforge/webhook/support/WebhookSecretCipher.java)、[WebhookSigner.java](../../../src/main/java/com/linkforge/webhook/support/WebhookSigner.java)

1. **简洁的单租户端点模型**：`PUT / GET / DELETE /api/webhooks/endpoint` + `POST /api/webhooks/endpoint/rotate-secret`（严格 JWT-only `ROLE_USER`，API Key 不可操作）。
2. **AES-256-GCM 认证加密落库（`Net-11`）**：
   - Webhook 验签需要服务端在出站时拿到**原始共享密钥**计算 HMAC，因此不能用不可逆哈希，而必须采用对称加密；
   - `WebhookSecretCipher` 使用主密钥环境变量 `LINKFORGE_WEBHOOK_SECRET_KEY` 执行 **AES-256-GCM**（每次加密生成全新 96-bit 随机 IV，绝不复用 Nonce，密文带认证标签防篡改，前缀版本化 `v1:`）；
   - **细节修补**：管理接口返回 `secretMasked` 时，先解密得到明文再生成安全掩码（如 `whsec_a1b2****`），绝不错误切片密文的 `v1:` IV 字节，更不回显完整明文！
   - **主密钥缺失安全降级**：`WebhookDeliveryRelay.drain()` 检测到 `!cipher.isAvailable()` 时跳过整批投递，**不消耗 `attempts` 重试次数、不改行状态**，等运维补齐密钥后无缝恢复。
3. **防篡改 + 防重放签名头 + 最小化 Payload（`Net-10/12`）**：
   - 每次 POST 均携带：
     - `X-LinkForge-Event-Id`（接收端幂等去重键）
     - `X-LinkForge-Timestamp`（Unix 秒，建议接收端校验 `|now - ts| <= 300s` 防重放）
     - `X-LinkForge-Signature: v1=HMAC-SHA256(secret, ts + "." + rawBody)`
   - 出站 Payload 严格最小化，**绝不外泄访客原始 IP 与完整 User-Agent/Referer**，降低 PII 隐私合规风险。

---

## 三、`PER_CLICK` vs `AGGREGATE` 聚合封窗与单调 `flush_seq`（联动 `Dist-06`、`MQ-07`、`Spring-06`）

- **源码坐标**：[WebhookAggregateFlusher.java](../../../src/main/java/com/linkforge/webhook/service/WebhookAggregateFlusher.java)、[AggregateWindows.java](../../../src/main/java/com/linkforge/webhook/support/AggregateWindows.java)、[V15__webhook_flush_state.sql](../../../src/main/resources/db/migration/V15__webhook_flush_state.sql)

面对某条营销短链一分钟涌入 10,000 次点击，如果每点一次就向租户服务器发一次 HTTP POST，不仅会打爆自己，还会把租户回调服务直接打挂！LinkForge 提供双投递模式：
- **`PER_CLICK`（逐次实时）**：`ClickStatsService.consume()` 在消费事务内直接写 `lf_webhook_delivery(PENDING)`；
- **`AGGREGATE`（窗口摘要聚合，高流量推荐）**：
  1. 消费事务将点击按 `(endpoint_id, window_start, link_id, variant)` 原子累加进 `lf_webhook_agg_buffer`；
  2. `WebhookAggregateFlusher` 按 **时间窗到期（默认 60s）** 或 **点击阈值（默认 100 次）** 双条件触发封窗；
  3. **单事务精准刷写与幂等序号（`Dist-06`）**：在同一个短事务里锁定当前窗的缓冲行 → 通过 `lf_webhook_flush_state` 为该端点分配**严格单调递增的 `flush_seq`** → 生成稳定事件 ID `digest-{endpointId}-{windowStart}-{seq}` 写入 `lf_webhook_delivery` → 删除已锁定的缓冲行！
  4. **两大边界收口**：
     - **超大摘要自动分片**：单窗超过 500 个 `(link, variant)` 桶时自动续篇拆分为 `-partN`，防止单条 HTTP Body 过大被租户网关拒收；
     - **迟到点击不丢弃（`MQ-07`）**：因 MQ 积压或延迟而晚到的历史窗点击，自动并入下一个开放窗口并显式标记 `late: true`，账目绝不凭空消失！

---

## 四、多实例租约认领 + 有界并发池消除跨租户队头阻塞（联动 `MySQL-15`、`Spring-02/06`、`JUC-01/05/06/09`、`Dist-11`）

- **源码坐标**：[WebhookDeliveryRelay.java](../../../src/main/java/com/linkforge/webhook/service/WebhookDeliveryRelay.java)、[WebhookDeliveryMapper.java](../../../src/main/java/com/linkforge/webhook/mapper/WebhookDeliveryMapper.java)、[V23__p2_lease_and_indexes.sql](../../../src/main/resources/db/migration/V23__p2_lease_and_indexes.sql)

早期单线程顺序发 Webhook 存在致命的**跨租户队头阻塞（Head-of-Line Blocking）**：只要租户 A 的回调服务器卡死超时 5 秒，排在后面的租户 B、C、D 全部跟着干等！

`v3.1.0` 的 `WebhookDeliveryRelay` 用四板斧彻底根治：
1. **短事务 `FOR UPDATE SKIP LOCKED` 认领（`MySQL-15`、`Spring-06`）**：在 `claimTx` 短事务内用 V23 索引 `idx_webhook_del_status_lock (status, locked_until, id)` 认领到期 `PENDING` 行与过期 `PROCESSING` 行，以 DB 时钟打 60 秒租约后**立刻提交释放行锁**，绝不在事务里发 HTTP！
2. **有界并发工作线程池 + `CompletableFuture.allOf` 背压（`JUC-06/09`）**：
   - 将认领到的批次分发给独立有界线程池 `webhook-relay-%d`（`LINKFORGE_WEBHOOK_RELAY_CONCURRENCY` 默认 `8`，硬钳制 `1..32`，命名线程用 `AtomicInteger` 便于 `jstack` 排查，`JUC-05`）；
   - 外层通过 `CompletableFuture.allOf(futures).join()` 等待整批收尾再结束本次 `@Scheduled(fixedDelay)` tick，**既消除慢租户阻塞其他租户，又保持天然背压不把任务队列堆爆**！
3. **优雅停机（`Spring-02`）**：`@PreDestroy shutdown()` 先 `shutdown()` 等待 5 秒排空在途投递，再 `shutdownNow()`，未完成的租约行 60 秒后自动被其他实例接管。
4. **移位保护指数退避 + 状态守卫（`Dist-11`）**：失败重试时对位移做上限截断防 `long` 溢出，结果回写严格带 `WHERE id = ? AND status = 'PROCESSING'` 并清空 `locked_until`。

---

## 五、SSRF 与 DNS Rebinding（TOCTOU）五步钉死闭环（联动 `Net-02/07/08/09/17`、`Dist-12`）

- **源码坐标**：[WebhookTargetGuard.java](../../../src/main/java/com/linkforge/webhook/support/WebhookTargetGuard.java)、[PinnedHttpSender.java](../../../src/main/java/com/linkforge/webhook/support/PinnedHttpSender.java)

这是你在安全面试里可以**直接绝杀面试官**的硬核设计！

### 5.1 为什么连“先查 DNS 校验 IP，再交给 JDK `HttpClient` 发请求”都是错的？
因为存在 **DNS Rebinding（TOCTOU 时间差漏洞，`Net-07/17`）**：
1. 攻击者控制一个 `TTL = 0` 的恶意域名 `rebind.evil.com`；
2. 第 1 次校验时，DNS 返回合法公网 IP `1.2.3.4` → 校验放行；
3. 第 2 次 JDK `HttpClient` 真正建连时重新解析 DNS，恶意 DNS 翻脸返回 `169.254.169.254`（云元数据）或 `127.0.0.1`（内网 Redis）→ 直接打穿内网！
4. 而且如果自己手动把 URL 主机名改成 IP 字符串，JDK `HttpClient` 又会拒绝修改受限的 `Host` 头，还会导致 **HTTPS TLS SNI 与证书域名校验失败（`Net-09`）**！

### 5.2 LinkForge 的终极解法：`WebhookTargetGuard` + Apache HttpClient 5 `PinnedDnsResolver`
1. **保存与发送双重校验 + 协议/重定向封死**：
   - 仅允许 `http`/`https`，严禁 `userinfo`；
   - `RequestConfig.setRedirectsEnabled(false)` **全面禁用自动跟随 302 重定向**（堵死公网地址 302 跳内网的绕过路径）。
2. **全量 IPv4 + 特殊 IPv6 保留/转换网段拦截（`WebhookTargetGuard.violationOf`）**：
   - 拦截全部 `InetAddress.getAllByName()` 返回地址（不漏任何一个 A/AAAA 记录！）：
     - 环回（`127.0.0.0/8`, `::1`）、私有网段（`10/8`, `172.16/12`, `192.168/16`, `fc00::/7`）、链路本地/云元数据（`169.254/16`, `fe80::/10`）、未指定（`0.0.0.0/8`, `::`）、CGNAT（`100.64.0.0/10`）、多播；
     - **高阶 IPv6 绕过网段全封杀**：**`::ffff:0:0:0/96`（SIIT）、`64:ff9b::/96`（Well-Known NAT64）、`64:ff9b:1::/48`（Local-Use NAT64）、`2001::/32`（Teredo）、`100::/64`（Discard-Only）与 `2001:db8::/32`（Documentation）**！
3. **单次解析 IP 原子钉死 + 保留原 Host & TLS SNI（`PinnedHttpSender.java`）**：
   - 构造 `PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(new PinnedDnsResolver(normalizeHost(uri.getHost()), pinnedAddresses))`；
   - 请求保留**原始域名 `URI`**，因此 HTTP `Host` 头、**TLS 握手 SNI 与 CA 证书域名校验（`Net-08/09`）全部 100% 正常工作**，但底层 TCP Socket **只允许连向刚刚校验通过的那组 `pinnedAddresses`**（对任何其他域名请求直接抛 `UnknownHostException`）！
   - 细节加分：`normalizeHost()` 剥离 RFC 3986 IPv6 字面量的 `[...]` 方括号，确保合法公网 IPv6 字面量 URL 也能精确匹配不误拒；`CloseableHttpClient` 与 `CloseableHttpResponse` 全程 `try-with-resources` 关闭，防 `CLOSE_WAIT` 连接泄漏（`Net-02`）！

---

## 六、面试怎么讲与自检清单

### 30 秒口述版
> LinkForge 的 Webhook 体系从加密、削峰、并发和防 SSRF 四个维度闭环：Endpoint Secret 用 AES-256-GCM 加密落库，出站带 `Timestamp + HMAC-SHA256` 签名防重放；支持 `PER_CLICK` 与 `AGGREGATE`（60 秒/100 点击双触发 + 单调 `flush_seq` + 超 500 桶分片 + 迟到标 `late:true`）；出站由 `WebhookDeliveryRelay` 短事务 `SKIP LOCKED` 认领后交有界线程池并行发包，消除跨租户队头阻塞；最关键的是用 **Apache HttpClient 5 + 自定义 `PinnedDnsResolver`**，对单次解析出的全部 IP 拦截包括 NAT64/SIIT/Teredo 在内的保留网段并钉死直连，同时保留原始 Host 与 TLS SNI，彻底封堵 DNS Rebinding 与 302 跳转 SSRF。

### 高频连环追问（3 题）
1. **为什么换成了 Apache HttpClient 5，而不用 JDK 17 自带的 `java.net.http.HttpClient` 来防 DNS Rebinding？**
   - 答：JDK `HttpClient` 不提供可插拔的 `DnsResolver`，且默认限制手动覆写 `Host` 请求头；如果把 URL 改成 IP 直连，HTTPS 的 TLS SNI 和证书域名校验都会直接失败。换成 Apache HttpClient 5 注入 `PinnedDnsResolver` 后，请求仍保持原域名 URI，既钉死了单次解析 IP，又完好保留 `Host`、SNI 和证书校验（`Net-09/17`）。
2. **Webhook 投递为什么要在 `WebhookDeliveryRelay` 里再建一个有界线程池，直接用 `@Scheduled` 串行发不行吗？**
   - 答：不同租户的回调服务器响应速度天差地别。串行发送时只要一个租户端点挂起超时 5 秒，整批里其他正常租户全部被阻塞（队头阻塞）；有界线程池（默认 8、上限 32）+ `CompletableFuture.allOf().join()` 既并行隔离了慢租户，又不会让定时调度无限积压内存任务（`JUC-09`、`Dist-11`）。
3. **如果一个黑客把 Webhook URL 设成 `http://[64:ff9b::169.254.169.254]/latest/meta-data/`，你们能拦住吗？**
   - 答：能！这是经典的 NAT64 IPv6 嵌入 IPv4 绕过手法。`WebhookTargetGuard` 专门实现了 `isNat64WellKnown`（`64:ff9b::/96`）、`isNat64LocalUse`（`64:ff9b:1::/48`）、`isIpv4Translated`（SIIT）和 `isTeredo`（`2001::/32`）检测，保存和发送双阶段直接拦截！

### 源码自检清单
- [ ] 阅读 [PinnedHttpSender.java](../../../src/main/java/com/linkforge/webhook/support/PinnedHttpSender.java)，核对 `PinnedDnsResolver`、`setRedirectsEnabled(false)` 与 `normalizeHost()`。
- [ ] 阅读 [WebhookTargetGuard.java](../../../src/main/java/com/linkforge/webhook/support/WebhookTargetGuard.java#L95-L200)，确认拦截的所有 IPv4/IPv6 保留网段。
- [ ] 阅读 [WebhookDeliveryRelay.java](../../../src/main/java/com/linkforge/webhook/service/WebhookDeliveryRelay.java#L111-L158)，看懂 `claimBatch` + `CompletableFuture.allOf` + `@PreDestroy`。
