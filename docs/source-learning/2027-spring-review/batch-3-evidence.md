# 2027 春招项目第三批验收记录

## T08 · 规则预览

`POST /api/links/{code}/preview` 读取属于当前调用者的短链。请求包含设备、系统、语言、带时区偏移的 ISO 8601 时刻，并通过 `draft` 提交目标和完整变体集，或通过 `version` 读取历史版本。两者都省略时读取当前发布版本。预览和跳转共用 MatchRule 候选筛选，返回每个候选的相对权重和归一化概率。

`NO_MATCH_USE_ALL` 表示条件均未命中且已退回全量候选。`SINGLE_TARGET` 返回原始目标。规则预览只解释候选阶段。实际跳转仍执行当前访问和目标策略。

Linux Chromium 在同一链接上验证跨午夜草稿的 25% / 75%，及另一时刻仅 B 的 100%。延迟返回的旧预览没有覆盖新版结果。真实 PATCH 发布 v2 后，已发布版本预览返回相同比例。第二个会话停用到 v3 时，旧编辑得到冲突，刷新后保留停用，访客收到 404。预览 API 回归核对租户隔离、全量回退和业务表无变化。[Chromium 通过日志](https://github.com/NorthAdb/LinkForge/actions/runs/46879075284/job/143456654061) · [API 回归](https://github.com/NorthAdb/LinkForge/actions/runs/46879075284/job/143452979322)

## T09 · 点击版本

跳转读取的版本进入同步明细与 Outbox 载荷。消费者回填明细时沿用载荷版本，回补同步记录时沿用持久化的版本。V19 之前的事件与明细保持版本为空，报表在独立的空版本桶展示。

`GET /api/links/{code}/stats/versions?days=7` 返回日期窗口起点、统计截至时间、应用时区和版本 × 变体的点击数。可用 `version=2` 只查某个版本。单目标点击的变体为空，A/a 按精确键分桶。窗口包含当前自然日，截至时间精确到秒。报表使用已持久化的点击明细，仅 Outbox 模式在消费回填后可见。

版本归因测试使用同名变体替换落地页，核对跳转实际选择的版本、同步明细、Outbox 载荷、消费者幂等、回补和 HTTP 版本报表。旧格式消息保留未知版本，覆盖仅 Outbox、普通链接、条件路由、版本窗口与跨租户访问。全量 Maven 执行 531 例，Node 契约与纯 prod 冒烟通过。[全量回归与冒烟](https://github.com/NorthAdb/LinkForge/actions/runs/46879075284/job/143452979322)

## T10 · 已知事件集、对账与恢复

夹具创建一个租户内的短链，以固定 UA 标记发出三次实际 GET。预期由夹具在发送前指定：v1/A、v2/A、v3/a 各一次。取到同步明细中的 eventId 后，只用它关联后续记录。比较器直接读取 SQL 导出的 Outbox、点击明细、去重、日汇总、维度与 Webhook 快照。Webhook 发出端关闭，独立检查有订阅的三条投递是否为 PENDING。

演练依次解除 Broker 绑定、等待三条已持久化事件的重试、恢复绑定并等待追平、用原载荷重放。最后修改 A 的汇总，要求比较器退出 1 并指出 A 桶差异，恢复后重新对账。另一条 GET 由隔离库的触发器拒绝写明细，记录该访问的 302、明细和 Outbox 均为空及 fail-open 指标。这次访问单列，不进入三条已持久化事件的分母。

隔离 Linux Ubuntu 24.04 的验收中，恢复绑定后 2 秒追平，三条已持久化事件的差额为 0。按原 eventId 重放后，去重表仍为 3 行，日汇总为 3，A/a 分别为 2/1，Webhook 为 3 条 PENDING。把 A 改为 3 时，差异表给出 `variant  "A"  2  3  1`；还原后最终差额为 0。另一次 GET 返回 302，点击明细和 Outbox 都没有写入，fail-open 指标为 1。两次独立样本分别耗时 2 秒与 5 秒。[首次独立对账](https://github.com/NorthAdb/LinkForge/actions/runs/46877479499/job/143450592672) · [T11 复跑对账](https://github.com/NorthAdb/LinkForge/actions/runs/46879192850/job/143457396778)

## T11 · 四周版复跑方式

在 Linux 安装 Docker、Java 17、Maven、Node.js 22。运行以下命令，以同一提交的发行包为输入。脚本使用一次性的数据库、消息代理和网络。浏览器运行通过回环地址访问临时应用端口。

```bash
mvn -B verify
node scripts/ui-contract-test.mjs
jar=$(find "$PWD/target" -maxdepth 1 -name 'linkforge-*.jar' -print)
commit=$(git rev-parse HEAD)
bash scripts/redirect-baseline.sh "$jar" "$commit" prod-smoke
export BROWSER_DEPENDENCIES="$(mktemp -d)"
npm install --prefix "$BROWSER_DEPENDENCIES" --no-audit --no-fund playwright@1.58.2
"$BROWSER_DEPENDENCIES/node_modules/.bin/playwright" install --with-deps chromium
bash scripts/redirect-baseline.sh "$jar" "$commit" console
bash scripts/redirect-baseline.sh "$jar" "$commit" reconcile
```

浏览器脚本在同一条短链上依次建立 v1、预览 1:3 草稿、发布 v2、由另一个会话停用到 v3、拒绝过期编辑、显式启用到 v4，再把 v1 规则作为 v5 发布。访客请求分别校验 v1、v2、v5 的 Location 和 v3 的 404。统计页按 v1 单目标、实际抽中的 v2 变体和 v5 单目标核对各 1 次点击。GitHub Actions 把截图放入 `routing-console`，把独立对账快照和差异表放入 `click-reconciliation`。

并发修复可以用 `1999451` 讲解。基线固定交错下，停用结束后释放旧的标题编辑，状态从 0 变回 1，访客得到 302。修复后的同类用例保持停用，GET 为 404；整组规则替换提交旧版本则收到带当前版本的 409。[改前输出](https://github.com/NorthAdb/LinkForge/actions/runs/46866128679/job/143407867717) · [改后用例](https://github.com/NorthAdb/LinkForge/actions/runs/46872011205/job/143428340587)

访客的每次公开请求从 MySQL 主库取得当前状态和版本。变体选择按这次读到的版本读取不可变规则快照，允许提交前已读到旧版本的在途请求按旧规则完成。此取舍保留每次访问的主库读取成本。双 Relay 在发出后、回写前的跨实例接管由 T12 验证，Linux 性能由 T13 对照。Webhook PENDING 只证明订阅事件已被登记，外部接收另外验证。[权威读取与双实例回归](batch-2-evidence.md#t07--两实例跳转)

Linux Ubuntu 24.04 Chromium 实测从 v1 建链到 v5 回滚通过。报表显示 v1 单目标、v2/B、v5 单目标各一次。发行包纯 prod 冒烟与测试在同一提交 `d8a0dbb` 通过。首次浏览器运行定位到详情按钮误用密钥卡的清理函数，修复后浏览器直接复测打开、保存与冲突。[首次浏览器失败日志](https://github.com/NorthAdb/LinkForge/actions/runs/46877377974/job/143450760147) · [同提交 Chromium 及截图制品](https://github.com/NorthAdb/LinkForge/actions/runs/46879192850/job/143457396431) · [同提交全量回归](https://github.com/NorthAdb/LinkForge/actions/runs/46879192850)
