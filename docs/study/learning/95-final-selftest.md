# 最终自测：综合模拟卷

> 项目题按课程编写时的实现和数字出题。涉及当前项目的作答先对照[春招验收](../source-learning/2027-spring-review/development-plan.md#交付状态与合并验证)与[性能报告](../../benchmarks/redirect-benchmark.md)。

对照原始学习目标的全面验收。**什么时候做**：[00-roadmap.md](00-roadmap.md) 的每个阶段末各做对应部分，面试前一周（w18）做全卷。**怎么判分**：每部分有达标线，不达标的域回对应文档，两周后重做该部分（不是重做全卷）。

规则：全部口述或手写，不查资料；录音回听是强制项——面试是说出来的，不是想出来的。

## A 卷：知识快答（33 题，达标线 27）

每题 60 秒内开始作答，2 分钟内讲完。题号后是答案所在文档。

| # | 题 | 出处 |
|---|----|------|
| 1 | HashMap 的 put 全流程与扩容？ | [11](11-java-collections.md) |
| 2 | ConcurrentHashMap 为什么快又安全？ | [11](11-java-collections.md) |
| 3 | `==` 与 equals 的三个坑？ | [10-03](java/10-03-equality-and-strings.md) |
| 4 | checked 与 unchecked 异常怎么选？ | [10-06](java/10-06-exceptions.md) |
| 5 | record 和 sealed 解决什么问题？ | [10-10](java/10-10-java17.md) |
| 6 | 线程池提交流程与拒绝策略？ | [13](13-concurrency.md) |
| 7 | volatile 保证什么不保证什么？ | [13](13-concurrency.md) |
| 8 | ThreadLocal 为什么会泄漏？ | [13](13-concurrency.md) |
| 9 | AQS 是什么，哪些组件基于它？ | [13](13-concurrency.md) |
| 10 | JVM 哪些区域共享哪些私有？ | [12](12-jvm.md) |
| 11 | 对象什么时候进老年代？ | [12](12-jvm.md) |
| 12 | G1 和 CMS 的核心区别？ | [12](12-jvm.md) |
| 13 | 三色标记为什么会漏标，怎么防？ | [12](12-jvm.md) |
| 14 | IoC/DI 解决什么问题？ | [30](30-spring-core.md) |
| 15 | Bean 生命周期与 AOP 代理生成时机？ | [30](30-spring-core.md) |
| 16 | 事务失效四场景？ | [30](30-spring-core.md) |
| 17 | 一次请求在 MVC 里的完整路径？ | [31](31-spring-boot-mvc.md) |
| 18 | 自动配置的两步机制？ | [31](31-spring-boot-mvc.md) |
| 19 | B+ 树为什么适合做索引？ | [40](40-mysql.md) |
| 20 | 最左前缀与覆盖索引？ | [40](40-mysql.md) |
| 21 | ReadView 四字段与 RC/RR 差异？ | [40](40-mysql.md) |
| 22 | 唯一索引为什么是并发兜底？ | [40](40-mysql.md) |
| 23 | 缓存穿透/击穿/雪崩各两套方案？ | [50](50-redis.md) |
| 24 | 双删为什么是延迟的？ | [50](50-redis.md) |
| 25 | 滑窗限流的 Lua 五步？ | [50](50-redis.md) |
| 26 | 消息丢失三环节与补丁？ | [51](51-rabbitmq-outbox.md) |
| 27 | Outbox 解决什么、代价是什么？ | [51](51-rabbitmq-outbox.md) |
| 28 | JWT 为什么不能真正登出？ | [32](32-spring-security.md) |
| 29 | TCP 为什么三次握手四次挥手？ | [20](20-network.md) |
| 30 | 强缓存与协商缓存的决策链？ | [20](20-network.md) |
| 31 | 方法里改对象与给参数重新赋值，外部为何一个可见一个不可见？ | [10-01](java/10-01-types-and-references.md) |
| 32 | 拆箱 NPE 常见在哪三类代码？Integer 缓存的保证范围？ | [10-04](java/10-04-wrappers-and-boxing.md) |
| 33 | 什么是类型擦除？它派生出哪几个"不能"？ | [10-05](java/10-05-generics.md) |

评分：能按「结论→机制→边界」三段讲完算对；只有结论不算。

## B 卷：场景分析（5 题，达标线 4）

从 [94-scenario-drills.md](94-scenario-drills.md) 的 20 题中**随机抽**（每次做换一批），遮住排查步骤口述四拍路径：确认现象→缩小范围→验证假设→修复防复发。评分看第一拍是否就找对了「先确认什么」。

## C 卷：手撕代码（3 题，达标线全部 20 分钟内完成）

从 [92-interview-coding.md](92-interview-coding.md) 的 20 张卡随机抽 3 张。要求：先复述题意与约束、说暴力解再优化、写完主动走一个例子、报复杂度带来源。缺一步扣半题。

## D 卷：项目讲述（10 问，达标线 9）

从 [91-interview-project.md](91-interview-project.md) 的追问树抽，必含这四问：

1. 讲一遍跳转的完整链路（对照 [81](81-linkforge-flows.md) 的十二站判定门）。
2. 为什么命中缓存还要读 DB？
3. 消息不丢是怎么保证的（讲到 Outbox 与幂等）。
4. 讲一个你亲自处理的故障（对照 [82](82-linkforge-decisions.md) 的 F1 时区案例，如实说是学习项目中的复现）。

其余六问从追问树随机。评分：被追问第三层还能答才算过。

## E 卷：简历与表达终检（全部通过）

- [ ] 每一行都能被追问两层而不虚（[91](91-interview-project.md)）。
- [ ] 数字全部在白名单内且带口径（[82](82-linkforge-decisions.md)）：211 例构成、fpp=1e-4、V1–V7、13→276 QPS（Windows 历史 / 固定窗口时期，早于当前 tip；B10 Linux bench 仍未跑）。
- [ ] 没有 ES/分库分表/K8s/百万 QPS/「精通」。
- [ ] 30 秒定位语能脱稿流利说（录音检查）。
- [ ] 5 分钟演示脚本完整走过一遍（环境起得来）。
- [ ] 能主动说出项目的三个诚实边界（Bloom 多实例、无熔断组件、bench 数字时期）。

## 结果处置

| 结果 | 动作 |
|------|------|
| A 卷 ≥27 且 B/C/D 达标 | 进入 [91](91-interview-project.md) 的模面节奏 |
| A 卷 21–26 | 不达标域按题号回文档，两周后重做 A 卷 |
| A 卷 <21 | 回到 [00-roadmap.md](00-roadmap.md) 检查是哪一阶段欠账，重走对应周 |
| E 卷有任一不过 | 简历不发出去，改完为止 |

## 自测

本卷的元问题：**做完 A–D 卷后，你能预测面试官最可能先问哪个问题吗？** 把预测写下来并准备答案——这份预测本身就是你薄弱环节的地图。
