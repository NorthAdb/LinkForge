# 2027 春招 P2 · 单条建链幂等验收

本次从 `a4308c0` 开发。旧行为复现提交为 `d579ea8`，实现提交为 `1b340ba`，密码指纹回归更新为 `a891311`，Redis 停服冒烟调整为 `7ca8bcd`。入口是携带 `Idempotency-Key` 的 `POST /api/links`。[任务书](development-plan.md#p2--有余量时按岗位选一项)

## 改前失败

HTTP 用例先完成建链，再删除该调用者对应的 Redis 结果，模拟首次提交已经成功且结果丢失。随后用原键和请求体重试。Linux CI 上两次请求均返回 200，第一次短链 ID 为 175，重试变为 176，短码也改变。该轮共执行 298 个集成用例，其中这个断言单独失败。[改前日志](https://github.com/NorthAdb/LinkForge/actions/runs/47052281771/job/144066921082)

## 实现与验收

V21 新表以租户、用户和键的 SHA-256 为联合主键。首次请求在同一 MySQL 事务锁定键、创建短链及初始路由快照，再保存请求指纹和原响应。其他实例等这一事务结束后读取已有结果。同键同体在有效期内重放原数据，同键异体仍返回 409。事务回滚后可以用同键发起下一次有效请求。24 小时为默认有效期，由 `LINKFORGE_IDEMPOTENCY_TTL_SECONDS` 配置。过期行定时限批清理，复用过期键无需等待清理。

| 复核入口 | 断言 |
| --- | --- |
| `CreateIdempotencyAndConcurrencyIT` | Redis 结果丢失后原响应一致，链接列表只有一条。冲突建链回滚后键仍可使用。后续编辑不改变历史创建响应。不同调用者可用同键，过期后可重新创建。 |
| `TwoInstanceRedirectIT` | 两个独立 HTTP 服务用不同的 Redis 前缀，共享 MySQL，同时提交同一键。两次响应数据一致，链接列表只有一条。 |
| `IdempotencyDeepeningIT` 与 `IdempotencyPasswordFingerprintIT` | 同键异体和密码不同仍返回 409，重放不占限流，旧 Redis 明文短码和 v2 指纹遵守升级前兼容口径。 |
| `prod-smoke` | Java 17 发行包只激活 prod。先提交带键建链，再停掉隔离 Redis，重试取回原响应，并确认 MySQL 只存在一条对应短链。 |

实现首轮的建链测试 8 例、双实例测试 5 例均通过。该轮唯一失败来自旧的密码指纹测试，它将新结果限定为 Redis `v3` 信封。更新后的测试核对 MySQL 中由 64 个十六进制字符组成的指纹，并保留旧 Redis 格式的兼容测试。`DimBreakdownIT` 两例通过。[首轮日志](https://github.com/NorthAdb/LinkForge/actions/runs/47053175504/job/144069926199)

第二轮 536 个 Maven 用例及 Node 契约通过。冒烟脚本在 Redis 停服后重新登录，登录限流的 Redis 调用触发客户端超时，未执行重放请求。修订后先获取访问令牌，停服后用原令牌重试建链。[脚本失败记录](https://github.com/NorthAdb/LinkForge/actions/runs/47054112101/job/144073097390)

修订后 Linux CI 的 Maven、Node 契约与纯 prod 冒烟均通过。隔离 MySQL 8.0、Redis 7 和 Java 17 环境观察到 `IDEMPOTENT CREATE OK redis=stopped rows=1`。该标记要求停服前后的 HTTP 响应数据完全一致，并断言数据库中只有一条对应短链。[开发分支回归与纯 prod 日志](https://github.com/NorthAdb/LinkForge/actions/runs/47055095957/job/144076352656)

## 复跑与升级

```bash
mvn -B -Dit.test=CreateIdempotencyAndConcurrencyIT,TwoInstanceRedirectIT,IdempotencyDeepeningIT,IdempotencyPasswordFingerprintIT,CsvImportIdempotencyIT verify
node scripts/ui-contract-test.mjs
bash scripts/redirect-baseline.sh "$PWD/target/linkforge-3.0.0.jar" "$(git rev-parse HEAD)" prod-smoke
```

部署时先停止旧实例的建链写入，让在途请求结束，再启动带 V21 的实例。MySQL 查无记录时，仍可读取 Redis 中尚未过期的旧结果。切换期间应保留旧 Redis 数据及密码指纹 pepper。旧版本仅写进 Redis 的记录已经丢失时，数据库无法反推相应的幂等键。进入 V21 后提交的新请求有 MySQL 结果可供重放。

CSV 导入继续由自己的 Redis 文件指纹和租约管理，单条建链回归也运行了原有导入用例。按功能发版回退到旧应用时，应先停止新实例写入并明确告知客户端 V21 写入的键无法由旧应用重放，V21 表保留供后续恢复。
