# 双版本生命周期回归 / Cross-version lifecycle regression

本轮验证 1.0.2 与 1.1.0 的共同功能使用同一份测试代码，多 AZ 专属功能单独验证。测试不要求两版内部实现相同。
The same shared tests exercise both versions; AZ-only functionality is verified separately.

## 测试范围 / Scope

| 用例 / Test | 检查 / Assertions |
| --- | --- |
| 运行中扩容与缩容 / Live expansion and shrink | HTTP 自动轮询感知新列表；新节点承接 SQL；重复地址不产生孤立池；缩容立即回收 idle，已持有事务可完成并在归还后关闭 |
| 整体替换节点 / Replace every address | 新节点加入后旧节点下线；旧事务不被提前关闭；旧节点的业务连接和探活连接最终全部关闭 |
| 空列表、HTTP 503 与恢复 / Empty response, HTTP 503, recovery | 故障响应不清空上一份可用配置；配置恢复后继续感知真实节点变化 |
| 重复扩缩容 / Repeated topology changes | 两轮扩缩容后业务计数和物理连接回归基线；manager 与节点统计一致 |
| proxy 宕机 / Proxy disconnect | 同时注入新建失败、已建连接 EOF 型 fatal；已有逻辑 SQL 报错；健康检查剔除；健康节点继续工作；恢复后重新参与分配 |
| 丢包读超时 / Packet-loss-shaped read timeout | 同时注入节点建连失败与已有 SQL 的 SocketTimeoutException 原因链；验证 fatal 分类、回收及恢复 |
| Druid 业务 SQL fatal / Druid business SQL fatal | 每种错误各 20 轮：断链、Socket 超时、OB -8001；仅注销受影响逻辑连接，重复关闭不重复扣数，fatal 后提交被拒绝，其他连接和后续借用继续执行 |
| 非连接型语句超时 / Statement-only timeout | 无连接故障原因的 SQLTimeoutException 不误判为 fatal，原连接可继续执行 |
| 多 AZ 动态替换（仅 1.1.0） / Live AZ replacement (1.1.0 only) | 运行中替换本 AZ 节点；降级期间更新兜底节点；恢复后只保留新的本 AZ 集合 |

## 资源断言 / Resource accounting

- `TrackingJdbcDriver` 独立记录真实模拟物理句柄的创建与关闭，不只看 lbd-stats；SQL 经 LBConnection/LBStatement 执行。夹具只接受专属 schema 的 JDBC URL，避免其他测试遗留的后台探活经静态 LBDriverEnv 污染资源计数。
- 缩容后旧节点的物理句柄归零，包括探活；全部逻辑连接关闭后，业务 logical/using/total 归零，仅保留当前节点各一条独立探活。
- Druid 关闭后业务资源归零；运行中 Druid 的逻辑池数量应与 manager 逻辑计数一致，实际物理打开数应等于 manager total 加独立探活数。
- Druid 1.2.28 的 DruidStatementConnection 可以缓存校验 Statement，在逻辑连接留池时绑定物理连接；因此不能把运行中的 using 非零直接判断为泄漏。最终关闭数据源后仍要求归零。
- 两版共用例不靠反射强制刷新或均衡，等待生产调度器执行轮询、健康检查和均衡；等待有明确上限。反射仅用于安装假 JDBC 驱动及测试结束后的调度清理。

The suite checks business behavior, independent physical handles, logical/physical accounting, and final cleanup. Cached validation statements may pin physical connections while Druid is alive; closing the data source must still release all business resources.

## GitHub 历史快照验证 / Historical GitHub snapshot verification (2026-12-23)

| 目标 / Target | 完整构建及测试 / Full verify | 共同生命周期用例 / Shared lifecycle suite |
| --- | --- | --- |
| 1.0.2-SNAPSHOT，1.0.2 / 04401da | 39 通过，0 失败，0 跳过 | 6 项远端联合 + 14 项 Druid，共 20 项通过 |
| 1.1.0-SNAPSHOT，main / e72e2e3 + 本轮测试 | 132 通过，0 失败，0 跳过 | 相同 20 项通过，另含多 AZ 专属回归 |

新增 11 项测试：6 项通用远端联合、4 项 Druid、1 项多 AZ。GitHub 1.0.2 从本地分支导出临时源码，覆盖同一份共用测试后执行完整构建，未修改该分支或其生产代码。1.1.0 在当前 GitHub main 工作区完整构建；本轮未修改生产代码。

反向验证（此前在内网仓完成，测试代码相同）：仅在临时 1.0.2 副本中将 LBConnection 恢复为 #9 修复前的 71ff8d7 实现，运行新增 Druid 断链恢复用例，得到 1 项断言失败、0 执行错误：`expected logical count 1, actual 2`。说明新增用例能检测原来的注销遗漏，而非只检查业务恢复。

完整计数、目标 commit、共用例 SHA-256 及反向验证结果见 [lifecycle-results-2026-12-23.json](lifecycle-results-2026-12-23.json)。本次没有重新运行历史跨连接池 280 组合矩阵。

Both full builds passed with zero skipped tests. The isolated pre-#9 negative control failed on the intended logical-count assertion (expected 1, actual 2), confirming regression sensitivity. Production code was unchanged.

## 1.0.2 发布候选 / 1.0.2 release candidate

当前 1.0.2 分支已将版本更新为 `1.0.2`，并单独保存 10 项通用回归；不包含多 AZ 生产功能或专属测试。上表的 `1.0.2-SNAPSHOT` 是较早验证的真实构建标识，保留历史信息。

正式版本号的发布候选验证：Java 8 core/Druid 33 项通过；Java 21 release profile 39 项通过（跳过 GPG 签名、不上传）。详见 [1.0.2 专属说明](lifecycle_regression_1.0.2.md) 和 [发布候选记录](lifecycle-results-1.0.2-release-candidate-2026-12-23.json)。main 继续使用 `1.1.0-SNAPSHOT`，保留多 AZ 功能与 132 项回归。

The 1.0.2 branch now uses version `1.0.2` and includes the shared regressions without AZ functionality. Its release candidate passed 33 Java 8 tests and 39 release-profile tests without signing or publication. The older snapshot labels above remain historical evidence; main retains version `1.1.0-SNAPSHOT` and AZ support.

## 运行 / Run

当前 main 的完整验证（config-server 需要 Java 21）：

```bash
mvnJDK21 clean verify
```

相同共用例验证本地 1.0.2 分支，使用 Java 8；不切换当前分支、不改目标分支、不 install/deploy：

```bash
python3 doc/compatibility/run_lifecycle_regression.py \
  --ref 1.0.2 --output /tmp/lbd-lifecycle-102
```

验证 1.0.2 的完整 reactor：

```bash
python3 doc/compatibility/run_lifecycle_regression.py \
  --ref 1.0.2 --maven mvnJDK21 --full-verify \
  --output /tmp/lbd-lifecycle-102-full
```

内网仓库对应分支为 `feature-v1.0.2` / `develop`，在内网执行上述脚本时把 `--ref 1.0.2` 替换为 `--ref feature-v1.0.2`。两边分别执行完整构建；上表记录 GitHub 的结果，反向验证的历史 commit 来自内网仓库。

脚本要求 Python 3.12+，从本地 Git ref 导出临时源码，再覆盖相同的四份共享测试/夹具。输出保留目标 commit、测试文件 SHA-256、Maven 日志和 Surefire XML；临时源码自动清理。对其他版本使用该脚本前须确认相关 Maven 测试依赖已具备。

The runner tests a local Git snapshot without branch switching or artifact installation. It preserves the target commit, shared-test fingerprints, Maven logs and Surefire XML.

## 边界 / Limits

使用真实 driver/provider/manager/Druid，HTTP 配置服务与物理 JDBC 为测试夹具。EOF 和 Socket 超时是异常注入，未实际对 OBProxy 执行 kill -9、防火墙 DROP 或 tc netem；不代表真实网络发现时延、长期负载或所有连接池组合均已验证。mock 摘要用于驱动 HTTP 变更/304，生产 config-server 的摘要与多 AZ 策略另由原有配置服务测试验证。

Disconnects and timeouts are injected failures, not real proxy termination or packet dropping. Real-network detection latency, soak/load tests and the full pool/version matrix remain separate validation tasks.
