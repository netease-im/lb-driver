# Fatal 异常处理与连接池兼容性

简体中文 | [English](fatal_error_EN.md)

本文区分 `1.0.0` 的失效连接继续使用问题、`1.0.1` 的修复，以及 [#9](https://github.com/netease-im/lb-driver/issues/9) 发现的逻辑连接注销遗漏。`1.0.2` 包含 `fc6c047` 引入的修复。2026-12-22 的历史兼容性结果使用当时的 `1.0.2-SNAPSHOT@fc6c047` 构建，保留该标识以便追溯；当前 `1.0.2` 发布候选的 39 项回归及构建结果见 [生命周期回归](compatibility/lifecycle_regression.md)。

## 1. 版本与升级结论

| lb-driver 版本 | Fatal 后的逻辑连接 | 需要注意的问题 |
| --- | --- | --- |
| `1.0.0` | 没有 broken 状态；部分后续调用仍可能成功返回 | `commit()` 可能静默不执行；可能在原事务上下文重新借连接；`isValid()` 恒为 false；关闭清理不健壮 |
| `1.0.1` | 标记 broken；拒绝后续提交和 SQL；`isClosed()` 为 true、`isValid()` 为 false | 部分连接池看到“已关闭”后跳过 `close()`，但逻辑计数尚未注销，产生 #9 |
| `1.0.2`，含 `fc6c047` 修复 | 保留 broken/closed 判定和后续操作拒绝，同时主动注销逻辑连接 | 本文可完成的隔离用例均未再发现 #9；仍需按实际版本和配置做集成验收 |

**不能为了避开 #9，就对所有连接池统一建议回退 `1.0.0`。** `1.0.1` 针对非 Druid 场景增加的失效连接保护仍有必要；`1.0.2` 保留这些行为并修正清理时机。

## 2. 三层连接与 #9 的根因

```text
应用持有的连接池代理
    → LBConnection（池视为底层连接，lb-driver 视为逻辑连接）
        → RealConnection / MySQL Connection（到 sql-proxy 的物理连接）
```

`ConnectionManager.returnConnection(realConnection)` 只归还/关闭物理连接，**不会减少逻辑连接计数**。逻辑计数由 `unregisterLogicalConnection()` 减少。

`1.0.1` 在 `errorWrapper()` 判断异常为 fatal 后，会标记 broken、处理坏物理连接，但没有主动注销逻辑连接。随后：

1. `isClosed()` 因 broken 返回 true。
2. 如果连接池据此不再调用底层 `close()`，逻辑计数残留。
3. 均衡任务按虚高的逻辑计数补建并保留物理连接。

单次遗漏只抬高一次目标；反复遗漏才会持续累积。坏物理连接已经关闭，也不代表不存在逻辑计数泄漏。

以下堆栈必须分别处理：

- `LBStatement → LBConnection.errorWrapper()`：包括业务 SQL 和连接池校验 SQL，能进入 #9 路径。
- `ConnectionManager.checkReachable0 → MySQL Statement`：使用独立探活连接，不直接产生本次逻辑注销遗漏。

`CommunicationsException` 等异常名本身不能证明泄漏。一个进程可能有多个 manager，必须汇总相同 URL 所对应的全部池；业务 `totalCount` 不包含独立探活连接。

## 3. 对其他连接池的实测影响

2026-12-22 使用真实连接池 jar、发布版 `lb-driver 1.0.1` 与含 `fc6c047` 的构建做对照。后端为模拟 JDBC 驱动，不连接真实数据库。以下“未复现”仅限本次版本、配置和用例，不等于该连接池所有用法都无问题。

| 连接池 | 已测版本 | `1.0.1` 是否复现 #9 | 含修复的构建 |
| --- | --- | --- | --- |
| HikariCP | 2.7.9、3.4.5、4.0.3、5.1.0、6.3.3、7.0.2 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| Commons DBCP 1 | 1.4 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| Commons DBCP 2，较早已测版本 | 2.0.1、2.1.1、2.2.0 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| Commons DBCP 2，其他已测版本 | 2.5.0、2.9.0、2.13.0 | **复现**：业务异常、借用校验失败、首次创建校验失败均有残留 | 残留归零，fatal 后提交仍被拒绝 |
| Tomcat JDBC Pool | 8.0.32、9.0.31、9.0.46 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| C3P0，显式测试 SQL | 0.9.2.1、0.9.5.2、0.9.5.5 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| C3P0，未指定测试 SQL | 0.9.5.2、0.9.5.5 | 未复现 | 未复现；fatal 后提交仍被拒绝 |
| C3P0，未指定测试 SQL | 0.9.2.1 | 元数据校验在注入前失败，不能据此判断 #9 | 同样未能完成借用；这是另一项兼容性限制 |
| Druid | 1.2.28 | **复现**：三类失败路径均有残留 | 残留归零，fatal 后提交仍被拒绝 |

没有检查 DBCP 2 的所有中间版本，不能据本表确定首次引入相关关闭策略的版本。

### 各连接池为什么不同

- **HikariCP**：已检查版本的 `PoolBase.quietlyCloseConnection()` 最终会调用底层 `close()`，因此能完成注销。异常分类与 lb-driver 不完全一致，例如本次 `HY000/-8001/NO ALIVE DATASOURCE`；不能把“不泄漏”等同于池一定立即替换坏连接。后续提交和 SQL 仍需由 LBConnection 拒绝。
- **DBCP 1.4**：`destroyObject → reallyClose → DelegatingConnection.close` 会调用底层关闭。看到 `isClosed()` 不代表它一定省略销毁，不能与 DBCP 2 混为一谈。
- **DBCP 2.5.0 / 2.9.0 / 2.13.0**：已测销毁路径在 `DelegatingConnection.closeInternal()` 中检查底层 `isClosed()`，为 true 时跳过底层关闭，产生与 Druid 同类的逻辑残留。2.13.0 发布字节码也核实了该分支。
- **Tomcat JDBC Pool**：已测 `PooledConnection.disconnect()` 会调用底层 `close()`。使用期间不应依赖它替应用阻止所有后续操作，应保留 lb-driver 的失效保护并配置校验。
- **C3P0**：已测 `NewPooledConnection.close()` 销毁路径调用底层关闭，部分清理是异步的。0.9.2.1 的默认 tester 使用 `DatabaseMetaData.getTables()`，而 lb-driver 不支持该元数据入口；本次可复现借用失败并最终出现 `StackOverflowError`。显式 `preferredTestQuery=SELECT 1` 时已测路径正常；该默认校验问题在修复前后都存在。

## 4. Druid 版本差异

此前固定 `lb-driver 1.0.1`，对 15 个 Druid 版本的三类失败路径、两种 sorter 配置共做了 90 个组合测试：

| Druid 版本 | 未配置 sorter | 显式配置 MySQL sorter |
| --- | --- | --- |
| 1.0.16 | 有路径复现 | 首次创建校验失败仍复现 |
| 1.1.5、1.1.10、1.1.14 | 业务 SQL fatal 路径复现 | 本次三类用例均未复现 |
| 1.1.23 | 三类路径复现 | 三类路径仍复现 |
| 1.2.6、1.2.8、1.2.18、1.2.20～1.2.24、1.2.27、1.2.28 | 三类路径复现 | 三类路径仍复现 |

仅配置 sorter 不是普遍有效的修复。未列出的 Druid 版本未验证；不建议为避开 driver 缺陷而直接回退旧连接池。

## 5. 校验方式不能只看连接池名字

“未指定校验 SQL”不等于所有连接池都调用 `Connection.isValid()`：

| 连接池/配置 | 本次检查的校验方式或限制 |
| --- | --- |
| HikariCP，未设 `connectionTestQuery` | 使用 JDBC4 `isValid()` |
| DBCP 1.4，未设 `validationQuery` | 校验代码检查 `isClosed()`，不能据此声称已探测后端 |
| DBCP 2、Tomcat JDBC，启用对应校验且未设 SQL | 可以走 `isValid()`；以实际配置和版本为准 |
| C3P0 0.9.2.1，未设 `preferredTestQuery` | 使用元数据校验，不能由 `isValid()` 的实现情况推断兼容 |
| C3P0 0.9.5.2 / 0.9.5.5，未设测试 SQL | 本次默认校验与故障用例可完成 |
| Druid 包装 LBDriver | 不应套用“原生 MySQL 驱动默认 COM_PING”的假设；需检查实际 checker、`validationQuery` 与堆栈 |

HikariCP 可能跳过刚使用过的连接校验。本次为了稳定覆盖借用校验，设置其 `aliveBypassWindowMs=0` 并让两轮操作间隔至少 3 ms。Tomcat 开启 `testOnConnect`、`testOnBorrow` 并将 `validationInterval` 设为 0。其他配置见验证程序。这些是隔离测试设置，不是建议在生产照搬的调优值。

## 6. `1.0.2` 修复保留了什么

`fc6c047` 没有把 fatal 连接改回可用，也没有移除 `isValid()`：

1. 仍标记 broken，并拒绝 fatal 后的提交和 SQL。
2. 在 fatal 清理路径主动注销逻辑连接，不再依赖外层池一定调用 `close()`。
3. 普通关闭和异常清理使用同一个同步、幂等注销方法，避免重复扣减；本次新增的同步锁属于单个 LBConnection，没有新增全局 manager 锁。
4. 清理失败不掩盖原始 SQL 异常。关闭完成后 `isClosed()` 为 true、`isValid()` 为 false。

连接现在已真正关闭，原先可能静默返回的 fatal 后 `rollback()` 也可能返回“连接已关闭”；应用应保留原始异常并放弃原事务，重新取连接后按业务语义重试整个事务。仅重试 `commit()` 不能恢复已经失败的事务。

已完成用例中，修复前后的 fatal 后提交检查都没有出现静默成功。尚未覆盖自定义异常分类器、XA/JTA、所有拦截器/包装器组合、真实代理重启或网络超时的时序。

## 7. 可重复验证与线上判据

本轮共 20 个连接池版本、两个 driver 构建、7 种用例组合，共 280 个组合。274 个完成且确认实际故障注入次数；C3P0 0.9.2.1 的 6 个默认校验组合在启动/借用前置步骤失败，未记为泄漏通过。修复构建的所有可完成组合在关闭池、等待异步清理及均衡后，逻辑和业务物理连接计数均为 0。

- 业务 SQL：分别注入 20 次 `08S01` 和 `HY000/-8001/NO ALIVE DATASOURCE`，并检查后续 `commit()` 被拒绝。
- SQL 借用校验：注入 20 次失败，验证后续正常查询能够执行。
- 首次创建校验：创建 3 个独立池，每个注入一次失败。
- 默认校验配置：业务异常检查及 20 次正常查询，不将其统称为 JDBC4 校验。
- 手动执行均衡加速验证；独立探活连接作为额外基线，不计入业务泄漏。

程序、完整结果及运行方法见 [compatibility/README.md](compatibility/README.md)。验证使用模拟物理连接，不能替代真实数据库、长时间资源、并发/故障恢复验收。

线上排查应同时比较池实际持有的底层连接数、每个 manager 的逻辑/物理计数，以及进程 TCP 连接数。池可以正常保留空闲连接；看到 idle 高不能单独证明泄漏。历史残留计数不会因替换磁盘上的 jar 自动消失，切换修复构建时需要受控重启等方式释放旧进程状态。
