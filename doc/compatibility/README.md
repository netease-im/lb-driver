# Connection-pool compatibility probes / 连接池兼容性复现

These are standalone documentation fixtures. They do not add pool dependencies to the lb-driver Maven modules and do not connect to a real database. The production driver and real pool libraries run against a simulated JDBC backend.

这些程序用于复核 [中文分析](../fatal_error.md) / [English analysis](../fatal_error_EN.md)，不增加 Maven 模块依赖，不执行真实数据库或网络故障注入。保留实际故障次数和关闭后的逻辑/物理计数，避免将未走到失败路径的用例误认为正常。

## Recorded results / 已记录结果

[results-2026-12-22.json](results-2026-12-22.json) contains 280 combinations across 20 pool versions, two driver builds and seven scenarios/configurations. Of these, 274 completed; six C3P0 0.9.2.1 default-validation checks failed before injection. The record includes the published `1.0.1` jar's SHA-256 and identifies the fixed build by commit `fc6c047`.

The preceding 15-version Druid comparison is recorded separately in [druid-results-2026-12-22.json](druid-results-2026-12-22.json): 90 combinations, fixed at lb-driver 1.0.1, three failure paths and two sorter configurations. That earlier probe injected 20 failures and used 30 balance ticks per case; it did not run the seven-scenario cross-pool matrix.

The current release version is `1.0.2`; its release-candidate verification is documented in [lifecycle_regression.md](lifecycle_regression.md). The historical JSON files retain their original `1.0.2-SNAPSHOT@fc6c047` build identifiers; that matrix was not rerun against the final-version candidate.

当前版本为 `1.0.2`，发布候选验证见 [生命周期回归](lifecycle_regression.md)。历史 JSON 保留实际测试的 `1.0.2-SNAPSHOT@fc6c047` 标识；不将历史矩阵改写为正式版本的验证结果。

The historical cross-pool records distinguish:

- `driver`: the published `1.0.1` artifact or the historical `1.0.2-SNAPSHOT@fc6c047` fix build.
- `validation=sql`: explicit validation SQL. `validation=default`: no explicit test SQL; this is not a claim that every pool uses JDBC4 `isValid()`.
- `scenario=business`: 20 business failures; `error=08` uses SQLState `08S01`, while `error=ob` uses `HY000`, code `-8001`, and `NO ALIVE DATASOURCE`. Subsequent commits must be rejected.
- `scenario=borrow`: 20 SQL validation failures followed by 20 successful business queries.
- `scenario=creation`: three fresh data sources, each with one injected validation failure; pools may retry and eventually return a healthy connection.
- `scenario=healthy`: 20 normal queries with the pool's default validation configuration.
- `logical` / `physical`: business counts after data-source close, asynchronous cleanup and manually accelerated rebalancing.
- `actualOpen`: simulated physical opens minus closes, including three independent health-check connections. A clean result is `logical=0`, `physical=0`, `actualOpen=3`.
- `status=startup-failed`: no leak conclusion; the default-validation prerequisite did not complete. This must not be counted as a pass.

## Run / 运行

Use **JDK 21** and Python 3.8+. The Java fixture is compiled for Java 8, but some tested pool versions require a newer runtime. The runner uses `JAVA_HOME` when set, otherwise Java on `PATH`.

Build the selected driver first:

```bash
mvnJDK21 -pl lb-driver,lb-driver-druid -am test
```

The runner only reads jars already present in your Maven repository. It does not download dependencies, install artifacts, publish anything or alter the project POMs. Pool coordinates and their dependency versions are listed in [run_pool_compatibility.py](run_pool_compatibility.py). Obtain the selected pool through your normal Maven dependency process if it is absent. The existing build provides the common slf4j-api and MySQL Connector/J jars.

Check the current fixed build against DBCP 2.13.0:

```bash
python3 doc/compatibility/run_pool_compatibility.py \
  --lb-driver lb-driver/target/classes \
  --pool dbcp2 --version 2.13.0 \
  --require-clean \
  --output /tmp/lb-driver-dbcp2-fixed.json
```

Compare the published, unfixed driver:

```bash
python3 doc/compatibility/run_pool_compatibility.py \
  --lb-driver "$HOME/.m2/repository/com/netease/nim/lb-driver/1.0.1/lb-driver-1.0.1.jar" \
  --pool dbcp2 --version 2.13.0 \
  --output /tmp/lb-driver-dbcp2-101.json
```

Check HikariCP, or select the SQL-based checks for C3P0 0.9.2.1:

```bash
python3 doc/compatibility/run_pool_compatibility.py \
  --lb-driver lb-driver/target/classes \
  --pool hikari --version 4.0.3 --require-clean

python3 doc/compatibility/run_pool_compatibility.py \
  --lb-driver lb-driver/target/classes \
  --pool c3p0 --version 0.9.2.1 --validation sql --require-clean
```

Omit `--version` to run all listed versions of a pool; repeat `--pool` to select several pools. Omitting `--pool` attempts the entire matrix and requires all listed jars. Use `--m2-repo` for another Maven repository path.

A nonzero exit means execution failed, fault coverage was incomplete, a post-fatal commit or healthy-query check failed, or `--require-clean` found residual business connections. Without `--require-clean`, a successfully reproduced residual leak is reported in the counters rather than treated as a runner failure. Unlisted configuration combinations have not been tested.

## Test settings and limitations / 配置与边界

- Pool size is capped at two where supported; all connections target three loopback proxy names handled by the fake driver, not real servers.
- Pool checkout/validation settings are explicitly configured. Hikari's validation bypass window is set to zero, with at least 3 ms between rounds. Tomcat uses `testOnConnect=true`, `testOnBorrow=true` and `validationInterval=0`.
- No custom pool sorters, validators, interceptors or XA/JTA are configured. The simulated errors are generic fatal `SQLException` instances, not actual network timeouts.
- The fixture waits up to two seconds for asynchronous closes, then invokes 30 rebalancer ticks. This accelerates lifecycle checks and does not describe production connection growth speed.
- C3P0 0.9.2.1 default validation uses metadata unsupported by lb-driver in this configuration. SQL-based checks complete; its default-validation failure must be assessed separately from #9.
- Real proxy restart/recovery timing, long-duration resources, contention/performance and application transaction retries remain outside these tests.

## Cross-version lifecycle regression / 双版本生命周期回归

See [lifecycle_regression.md](lifecycle_regression.md) for live topology changes, proxy disconnect/timeout, Druid business-fatal recovery, resource assertions, and the runner for testing the same fixtures against 1.0.2 and 1.1.0.

运行中扩缩容、节点替换、proxy 断开/超时、Druid 业务 fatal 恢复及双版本执行方式见 [生命周期回归](lifecycle_regression.md)。这组用例不计入上面的历史连接池兼容性矩阵。

1.0.2 分支已单独保存通用回归，不包含多 AZ 专属测试；发布候选的 33/39 项验证与命令见 [1.0.2 回归说明](lifecycle_regression_1.0.2.md)。

The 1.0.2 branch contains only the shared tests. See [1.0.2 regression details](lifecycle_regression_1.0.2.md) for its release-candidate checks and commands.
