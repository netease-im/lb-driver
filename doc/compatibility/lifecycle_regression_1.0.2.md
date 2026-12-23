# 1.0.2 通用生命周期回归 / Shared lifecycle regression

本文适用于 `1.0.2` 分支；main 的多 AZ 测试见 [双版本回归说明](lifecycle_regression.md)。
This document describes the `1.0.2` branch, not main.

本分支单独移植适用于 1.0.2 的通用回归，不合并 main，不引入多 AZ 生产能力或 AZ 专属测试。与 main 的四份共用测试/夹具保持一致。
This branch ports only shared lifecycle tests. It does not merge main or introduce AZ functionality or AZ-specific tests.

## 覆盖范围 / Coverage

新增 10 项：6 项 RemoteConnectionLifecycleTest 与 4 项 Druid 业务回归。Druid 原有 10 项保留，共 14 项；配置服务原有 6 项保留。

| 场景 / Scenario | 验证 / Assertions |
| --- | --- |
| HTTP 轮询扩容、缩容 / Live expansion and shrink | driver 自动感知；新节点承接 SQL；重复地址无孤立池；idle 主动回收，旧事务完成并归还后关闭 |
| 整体替换节点 / Replace all addresses | 新节点先加入；旧事务不被提前关闭；旧节点业务和探活物理句柄最终归零 |
| 空配置、503 与恢复 / Empty config, HTTP 503, recovery | 故障响应保留最后可用列表；配置服务恢复后继续感知节点变化 |
| 重复扩缩容 / Repeated changes | 两轮变更后业务资源归零，节点与 manager 统计一致 |
| 模拟宕机 / Disconnect injection | 新建失败、已有 SQL 的 EOF 型 fatal、健康检查剔除、健康节点可用、恢复后重新分配 |
| 模拟丢包读超时 / Socket timeout injection | 通过 SocketTimeoutException 原因链验证 fatal 分类、连接回收与节点恢复 |
| Druid 业务 fatal / Druid business fatal | 断链、Socket 超时、OB -8001 各 20 轮；只注销坏逻辑连接，重复 close 不重复扣数，fatal 后禁止提交，其他连接和后续借用可继续执行 |
| 非连接型 SQL 超时 / Statement-only timeout | 无连接故障原因的 SQLTimeoutException 不误判 fatal，原连接继续执行 |

## 资源断言 / Resource assertions

- SQL 经真实 LBConnection/LBStatement 执行，TrackingJdbcDriver 独立跟踪物理句柄创建和关闭，而非只依赖 lbd-stats。
- 全部逻辑连接关闭后 logical/using/total 归零，独立探活按现有节点每节点一条单独计算；缩容节点的业务与探活均要求关闭。
- Druid 运行中核对逻辑池与 manager 的逻辑计数、节点与 manager 的物理计数、实际打开句柄数；关闭数据源后业务资源必须全部归零。
- Druid 1.2.28 的缓存校验 Statement 可以在逻辑连接留池时绑定物理连接，运行中 using 非零不直接视为泄漏。
- 新夹具只接受专属 schema，避免别的用例遗留的后台探活经静态 LBDriverEnv 污染计数。健康检查、HTTP 刷新和均衡均由生产调度器执行，测试不强制调用刷新/均衡；反射仅用于替换物理驱动和测试结束清理。

## 本次验证 / Results (2026-12-23)

| 命令 / Command | 结果 / Result |
| --- | --- |
| Java 8：core + Druid 的 `test` | 33 项通过，0 失败，0 跳过 |
| Java 21：`-Prelease -Dgpg.skip=true clean verify` | 完整 reactor 成功，39 项通过，0 失败，0 跳过 |

已确认四份共享测试/夹具与 main 字节一致，未引入 ConnectionManagerMultiAzTest 或多 AZ 生产类，core 制品保持 Java 8 字节码且不包含测试/JUnit/Druid 类。本次保留用户原有暂存发布改动，未签名、未上传、未提交。

完整记录与共用文件 SHA-256 见 [发布候选验证结果](lifecycle-results-1.0.2-release-candidate-2026-12-23.json)。
The release-candidate build passed without signing or publishing. Shared fixtures match main exactly; AZ-only tests and production code are excluded.

## 运行 / Run

Java 8 核心库及 Druid 回归：

```bash
mvnJDK8 -pl lb-driver,lb-driver-druid -am test
```

完整发布候选检查（config-server 需要 Java 21；跳过签名，不上传）：

```bash
mvnJDK21 -Prelease -Dgpg.skip=true clean verify
```

对任意本地 Git ref 重放相同共用例，使用临时源码，不切分支、不改目标 ref、不 install/deploy：

```bash
python3 doc/compatibility/run_lifecycle_regression.py \
  --ref 1.0.2 --output /tmp/lbd-lifecycle-102
```

完整 reactor 使用 `--maven mvnJDK21 --full-verify`。脚本要求 Python 3.12+，输出 commit、共用文件 SHA-256、日志和 Surefire XML。`--ref` 读取已提交快照；要验证当前暂存/未提交的 release 改动，应直接执行上述 Maven 命令。

## 边界 / Limits

真实 driver/provider/manager/Druid 配合 mock HTTP 服务和模拟 JDBC 后端。EOF、Socket 超时为异常注入，未实际对 OBProxy 执行 kill -9、网络 DROP 或 tc netem；未做长期负载或重跑历史跨连接池 280 组合矩阵。生产配置服务的 MD5/304 行为由其原有测试另行验证。

These are simulated JDBC failures, not real proxy termination or packet dropping. Signing, publication, real-network timing, soak/load tests and the historical full pool/version matrix are outside this run.
