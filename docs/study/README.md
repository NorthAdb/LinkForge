# Study & Interview Hub (`docs/study/`)

本目录汇集了 LinkForge `v3.1.0` 的**全景源码串联教材、无屏技术面冲刺手册、历史批次验收证据与阶段开发日志**，与面向外部读者和工程运维的产品文档（[`docs/`](../README.md)）清晰隔离。

## 目录结构

| 路径 | 内容说明 |
|------|----------|
| [`handbook/`](handbook/00-全景学习地图与128题映射.md) | **LinkForge `v3.1.0` 全景串联教材（推荐入口）**：9 章源码精读 + 6 张源码实证 Archify 交互图 + 128 道 Java 后端基础题全景映射表 |
| [`interview/resume.md`](interview/resume.md) | A4 一页简历即插即用版、按岗位微调建议、口述红线与 12 道高频追问速答 |
| [`interview/demo-talk.md`](interview/demo-talk.md) | 无屏技术面实战手册：30s 开场钩子、90s 架构口述、5 大三层连环深挖与卡壳救场话术 |
| [`evidence/`](evidence/README.md) | 2027 春招阶段批次验收证据（并发发布/回滚、对账恢复、幂等迁移、RabbitMQ 升级与基线记录） |
| [`progress.md`](progress.md) | 历史阶段开发日志与历次审计/手验归档（供追溯，产品现状请以 [产品文档](../README.md) 与代码为准） |

## 推荐学习与备面顺序

1. **先通读源码教材**：从 [00-全景学习地图与128题映射.md](handbook/00-全景学习地图与128题映射.md) 进入，按 `01` → `09` 顺序结合代码与 Archify 交互图打通全链路。
2. **再进入面试冲刺**：结合 [resume.md](interview/resume.md) 与 [demo-talk.md](interview/demo-talk.md) 做无屏口述与三层追问演练。
3. **核对工程细节与压测**：随时交叉查阅产品文档区的 [架构设计](../README.md#-架构设计-docsarchitecture)、[性能压测](../benchmarks/redirect-benchmark.md) 与 [运维演练](../guides/operations-and-drills.md)。

> 如需了解 LinkForge 的快速启动、API / 配置 / 指标参考，请返回 [产品文档中心](../README.md) 或项目首页 [README.md](../../README.md)。
