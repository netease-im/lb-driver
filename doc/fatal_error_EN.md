# Fatal errors and connection-pool compatibility

English | [简体中文](fatal_error.md)

This document separates the broken-connection behavior in `1.0.0`, its fixes in `1.0.1`, and the missed logical unregistration reported in [#9](https://github.com/netease-im/lb-driver/issues/9). Version `1.0.2` includes the fix introduced by `fc6c047`. Historical compatibility results from 2026-12-22 retain the actual tested build identifier, `1.0.2-SNAPSHOT@fc6c047`, for traceability. See [lifecycle regression](compatibility/lifecycle_regression.md) for the current `1.0.2` release-candidate build and its 39 passing tests.

## 1. Version guidance

| lb-driver | Behavior after a fatal error | Relevant limitations |
| --- | --- | --- |
| `1.0.0` | No broken state; some subsequent operations can return successfully | `commit()` can silently do nothing; later SQL can acquire another physical connection in the old transaction context; `isValid()` always returns false; close cleanup is not robust |
| `1.0.1` | Marks the connection broken; rejects subsequent commits and SQL; reports closed and invalid | A pool can skip `close()` because `isClosed()` returns true, leaving the logical count registered: #9 |
| `1.0.2`, including the `fc6c047` fix | Keeps broken-connection protection and proactively unregisters the connection | No #9 residual counts in the completed isolated checks below; deployment-specific integration testing is still needed |

**A blanket downgrade to `1.0.0` is not a suitable cross-pool recommendation.** The protections introduced in `1.0.1` remain necessary. The fix preserves them and corrects cleanup timing.

## 2. Connection layers and root cause

```text
Application-facing pool proxy
    → LBConnection (underlying connection to the pool; logical connection to lb-driver)
        → RealConnection / MySQL Connection (physical connection to sql-proxy)
```

`ConnectionManager.returnConnection(realConnection)` returns or closes a physical connection. It **does not decrement the logical count**. Logical unregistration is a separate operation.

In `1.0.1`, fatal-error handling marks the logical connection broken and disposes of the unhealthy physical connection, but does not unregister the logical connection. Since `isClosed()` returns `isClosed || isBroken`, a pool can then skip the required `close()`. The rebalancer maintains physical connections against the inflated logical count.

One missed unregistration adds one discrepancy; repeated misses cause accumulation. Successfully closing the original unhealthy physical connection does not rule out a logical-count leak.

Distinguish these call paths:

- `LBStatement → LBConnection.errorWrapper()`: business SQL and pool validation SQL can enter #9.
- `ConnectionManager.checkReachable0 → MySQL Statement`: a dedicated health-check connection; its failure does not directly cause this missed logical unregistration.

An exception name alone is insufficient evidence. A process can have multiple managers, and independent health-check connections are outside business `totalCount`.

## 3. Measured impact on other pools

On 2026-12-22, real pool jars were tested with the published `lb-driver 1.0.1` artifact and the build containing `fc6c047`. Physical JDBC connections were simulated; no real database or network fault injection was used. “Not reproduced” is limited to the versions, configurations and scenarios tested.

| Pool | Tested versions | #9 with `1.0.1` | Build containing the fix |
| --- | --- | --- | --- |
| HikariCP | 2.7.9, 3.4.5, 4.0.3, 5.1.0, 6.3.3, 7.0.2 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| Commons DBCP 1 | 1.4 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| Commons DBCP 2, earlier tested versions | 2.0.1, 2.1.1, 2.2.0 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| Commons DBCP 2, other tested versions | 2.5.0, 2.9.0, 2.13.0 | **Reproduced** for business errors, checkout validation and initial-creation validation | Residual counts cleared; post-fatal commits still rejected |
| Tomcat JDBC Pool | 8.0.32, 9.0.31, 9.0.46 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| C3P0, explicit test SQL | 0.9.2.1, 0.9.5.2, 0.9.5.5 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| C3P0, no explicit test SQL | 0.9.5.2, 0.9.5.5 | Not reproduced | Not reproduced; post-fatal commits still rejected |
| C3P0, no explicit test SQL | 0.9.2.1 | Metadata validation failed before injection; no #9 conclusion | Same prerequisite failure; a separate compatibility limitation |
| Druid | 1.2.28 | **Reproduced** in all three failure paths | Residual counts cleared; post-fatal commits still rejected |

Intermediate DBCP 2 releases were not exhaustively checked. This table does not identify the first release introducing the relevant close policy.

### Why the pools differ

- **HikariCP:** the inspected `PoolBase.quietlyCloseConnection()` implementations eventually call the underlying `close()`. Its exception classification can differ from lb-driver, as with the tested `HY000/-8001/NO ALIVE DATASOURCE` error. No residual leak does not imply immediate replacement of every broken connection. LBConnection must still reject further SQL and commits.
- **DBCP 1.4:** `destroyObject → reallyClose → DelegatingConnection.close` invokes the underlying close. An `isClosed()` check does not by itself mean destruction is skipped. DBCP 1 and DBCP 2 must be assessed separately.
- **DBCP 2.5.0 / 2.9.0 / 2.13.0:** the tested destruction path checks the delegate's `isClosed()` in `DelegatingConnection.closeInternal()` and can skip closing it, leaving the same logical-count discrepancy as Druid. The 2.13.0 published bytecode confirms this branch.
- **Tomcat JDBC:** the tested `PooledConnection.disconnect()` calls the underlying `close()`. Retain driver-level broken-connection protection and configure validation; do not assume the pool blocks all subsequent application operations.
- **C3P0:** the inspected `NewPooledConnection.close()` destruction path calls the underlying close; some cleanup is asynchronous. In 0.9.2.1, the default tester uses `DatabaseMetaData.getTables()`, unsupported by lb-driver. The isolated check failed checkout and eventually raised `StackOverflowError`. An explicit `preferredTestQuery=SELECT 1` completed the tested scenarios. The default-validation limitation exists both before and after this fix.

## 4. Druid version differences

A preceding comparison fixed lb-driver at `1.0.1` and tested 15 Druid versions across three failure paths and two sorter configurations: 90 combinations.

| Druid | No explicit sorter | Explicit MySQL sorter |
| --- | --- | --- |
| 1.0.16 | Some paths reproduced | Initial-creation validation still reproduced |
| 1.1.5, 1.1.10, 1.1.14 | Business-SQL fatal path reproduced | None of the three tested paths reproduced |
| 1.1.23 | All three paths reproduced | All three paths still reproduced |
| 1.2.6, 1.2.8, 1.2.18, 1.2.20–1.2.24, 1.2.27, 1.2.28 | All three paths reproduced | All three paths still reproduced |

Configuring a sorter is not a general fix. Unlisted releases were not tested. Avoid changing to an old pool solely to compensate for a driver lifecycle defect.

## 5. Validation depends on configuration and version

Omitting validation SQL does not mean every pool calls `Connection.isValid()`:

| Pool/configuration | Observed or inspected validation behavior |
| --- | --- |
| HikariCP, no `connectionTestQuery` | JDBC4 `isValid()` |
| DBCP 1.4, no `validationQuery` | The validation code checks `isClosed()`; this is not proof of a backend probe |
| DBCP 2 / Tomcat JDBC, relevant validation enabled, no SQL | Can use `isValid()`; check the actual version and configuration |
| C3P0 0.9.2.1, no `preferredTestQuery` | Metadata-based validation; implementing `isValid()` alone does not establish compatibility |
| C3P0 0.9.5.2 / 0.9.5.5, no test SQL | The tested default-validation and failure scenarios completed |
| Druid wrapping LBDriver | Do not assume the native-MySQL default COM_PING path; inspect the actual checker, query and stack |

HikariCP can bypass validation for recently used connections. For deterministic checkout coverage, the probe sets `aliveBypassWindowMs=0` and spaces operations by at least 3 ms. Tomcat enables `testOnConnect` and `testOnBorrow`, with `validationInterval=0`. These are isolated-test settings, not production tuning recommendations.

## 6. Behavior preserved by the fix

`fc6c047` does not make broken connections usable again or remove `isValid()` support:

1. Fatal errors still mark connections broken and reject subsequent commits and SQL.
2. Fatal cleanup proactively unregisters the logical connection, without assuming the outer pool will call `close()`.
3. Normal and error cleanup share synchronized, idempotent unregistration. The added synchronization is per LBConnection; no new global manager lock was added.
4. Cleanup errors do not replace the original SQL exception. Completed closure reports closed and invalid.

Because the connection is now actually closed, a post-fatal `rollback()` that could previously return without work can also report a closed connection. Preserve the original error and abandon the failed transaction. Retry the whole transaction on a new connection according to application semantics; retrying `commit()` alone cannot restore it.

Post-fatal commit checks in all completed scenarios rejected the operation with both driver builds. Custom sorters, XA/JTA, arbitrary interceptors/wrappers, real proxy restarts and network-timeout timing are outside this validation.

## 7. Reproduction and production checks

The cross-pool comparison covers 20 pool versions, two driver builds and seven configurations/scenarios: 280 combinations. Of these, 274 completed with verified injection counts. Six default-validation combinations for C3P0 0.9.2.1 failed during setup/checkout and were not counted as leak-free results. Every completed fixed-build combination had zero logical and business physical counts after pool closure, asynchronous cleanup and rebalancing.

- Business SQL: 20 `08S01` errors and 20 `HY000/-8001/NO ALIVE DATASOURCE` errors per configuration; verify subsequent commits are rejected.
- SQL checkout validation: 20 failures, followed by successful normal queries.
- Initial-creation validation: three independent pools with one injected failure each.
- Default validation: business-failure checks and 20 normal queries; not universally labeled JDBC4 validation.
- Rebalancing is invoked manually to accelerate checks. Dedicated health-check connections form a separate baseline.

See [compatibility/README.md](compatibility/README.md) for the standalone program, full results and commands. Simulated physical connections do not replace real database, concurrency, long-duration resource or recovery testing.

In production, compare the pool's actual delegate count, each manager's logical/physical counts, and process TCP connections. Retained idle connections alone do not prove a leak. Replacing a jar on disk does not remove historical process state; use a controlled restart or equivalent lifecycle cleanup when applying the fix.
