# Study & Interview Archive (`docs/study/`)

本目录归档了 LinkForge 开发过程中的**个人学习笔记、源码精读教程、阶段开发日志与面试准备资料**，与面向外部读者和工程运维的产品文档（[`docs/`](../README.md)）清晰隔离。

## 目录结构

| 路径 | 内容说明 |
|------|----------|
| [`source-learning/`](source-learning/00-README.md) | 围绕 LinkForge 源码编写的 15 模块体系精读课程、专题演练、架构图与阶段验收记录（含 `2027-spring-review/`） |
| [`learning/`](learning/README.md) | Java / Spring / MySQL / Redis / RabbitMQ / 分布式等基础与面试知识学习库 |
| [`interview/resume.md`](interview/resume.md) | A4 一页简历即插即用版、按岗位微调建议、口述红线与 12 道高频追问速答 |
| [`interview/demo-talk.md`](interview/demo-talk.md) | 无屏技术面实战手册：30s 开场钩子、90s 架构口述、5 大三层连环深挖与卡壳救场话术 |
| [`progress.md`](progress.md) | 历史阶段开发日志与历次审计/手验归档（供追溯，产品现状请以 [产品文档](../README.md) 与代码为准） |

## 校验脚本

- 源码精读校验：`python -I docs/study/source-learning/tools/check_docs.py`
- 知识库校验：`python docs/study/learning/check.py`

> 如需了解 LinkForge 的系统架构、快速启动、API / 配置 / 指标参考或压测报告，请返回 [产品文档中心](../README.md) 或项目首页 [README.md](../../README.md)。
