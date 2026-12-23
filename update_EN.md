# 1.0.2 (2026/12/23)
### Fixes
* Fix missed logical unregistration and physical connection accumulation when pools skip closing a fatal-broken connection based on `isClosed()` ([#9](https://github.com/netease-im/lb-driver/issues/9))
* Preserve the 1.0.1 broken-connection protections and use idempotent unregistration to prevent duplicate counter decrements
* Recheck closed and healthy state after acquiring the existing connection monitor, preventing physical creation after closure or an earlier creation failure without expanding the existing lock scope ([#10](https://github.com/netease-im/lb-driver/issues/10))
* Deduplicate proxy addresses during driver initialization/node additions and config-server parsing/responses to prevent orphan pools and physical connection leaks; preserve the MD5 algorithm and cache checks. Previously unique lists retain their digest; legacy digests containing duplicates require one refresh ([#11](https://github.com/netease-im/lb-driver/issues/11))

### Documentation and Validation
* Add 10 shared lifecycle regressions covering live topology changes, config recovery, simulated proxy disconnect/socket timeout, and Druid business-fatal cleanup; assert business recovery, connection counts, and physical handle closure without introducing AZ functionality; see [regression details](doc/compatibility/lifecycle_regression.md)
* Add version-specific impact analysis and standalone checks for Druid, HikariCP, DBCP 1/2, C3P0 and Tomcat JDBC Pool; see [pool compatibility](doc/fatal_error_EN.md) for scope and limitations


# 1.0.1 (2026/08/13)
### Added
* Default the config-server port to 80 when it is omitted from the remote URL

### Fixed
* Fixed logical connections allowing subsequent operations after fatal SQL exceptions on the underlying physical connection
* Fixed connection close cleanup to always unregister logical connections and prevent unhealthy physical connections from returning to the pool
* Implemented `isValid()` (previously a stub that always returned false) so connection pools can validate logical connections correctly: closed or broken connections return false, idle connections return true, and held connections delegate to the underlying physical connection's `isValid()`
* Hardened the fatal-error path: mark the logical connection broken before releasing the physical connection to avoid a transient misjudgment by concurrent `isValid()`; made `realConnection` volatile; close-Statement exceptions no longer mask the original fatal exception
* `isClosed()` now returns true when the connection is closed or broken by a fatal error (previously a broken connection still returned false, inconsistent with its unusable state)

> See [doc/fatal_error.md](doc/fatal_error.md) for details on the fatal-error handling changes, compatibility with connection pools (Druid / HikariCP / DBCP / c3p0 / tomcat-jdbc), and version recommendations.

### Security
* Restricted `/health/online` and `/health/offline` to loopback addresses by default; set `-DconfigServerOnlineOfflineLoopbackOnly=false` to disable the restriction

# 1.0.0 (2026/01/12)
### Added
* Initial release
