# 1.0.2（2026/12/23）
### 修复
* 修复 fatal 异常后部分连接池根据 `isClosed()` 跳过关闭而造成逻辑计数残留、物理连接累积的问题（[#9](https://github.com/netease-im/lb-driver/issues/9)）
* 保留 1.0.1 的失效连接保护，通过幂等注销避免异常清理和重复关闭时重复扣减计数
* 建连线程取得已有对象锁后再次检查关闭和健康状态，避免等待期间已关闭或建连失败的对象再次创建物理连接；不扩大现有持锁范围（[#10](https://github.com/netease-im/lb-driver/issues/10)）
* 对 driver 初始化/新增节点及 config-server 配置解析/响应中的重复 proxy 地址去重，避免孤立连接池和物理连接泄漏；保留现有 MD5 算法与缓存判断，无重复列表摘要不变，旧的含重复项摘要会刷新一次（[#11](https://github.com/netease-im/lb-driver/issues/11)）

### 文档与验证
* 补充 10 项通用生命周期回归，覆盖运行中扩缩容、配置异常恢复、模拟 proxy 宕机/Socket 超时与 Druid 业务 fatal 清理；核对业务恢复、连接计数和实际物理句柄关闭，不引入多 AZ 功能；见 [回归说明](doc/compatibility/lifecycle_regression.md)
* 补充 Druid、HikariCP、DBCP 1/2、C3P0、Tomcat JDBC Pool 的版本影响及独立复现程序；具体范围和限制见 [连接池兼容性](doc/fatal_error.md)


# 1.0.1（2026/08/13）
### 新增
* remote URL 省略 config-server 端口时默认使用 80

### 修复
* 修复底层物理连接发生致命 SQL 异常后，逻辑连接仍可继续执行后续操作的问题
* 修复连接关闭时清理失败可能导致逻辑连接未注销或异常物理连接回池的问题
* 实现 `isValid()`（此前为恒返回 false 的占位实现），使连接池能正确校验逻辑连接：已关闭或已损坏的连接返回 false，空闲态返回 true，持有物理连接时委托其 `isValid()` 实测
* 健壮化致命异常处理路径：先将逻辑连接标记为损坏再释放物理连接，避免并发 `isValid()` 短暂误判；`realConnection` 改为 `volatile`；关闭 Statement 的异常不再掩盖原始 fatal 异常
* `isClosed()` 现在在连接已关闭或因 fatal 损坏时都返回 true（此前损坏连接仍返回 false，与实际不可用状态不一致）

> 致命异常处理的改动细节、与各连接池（Druid / HikariCP / DBCP / c3p0 / tomcat-jdbc）的兼容性及版本选择建议，详见 [doc/fatal_error.md](doc/fatal_error.md)。

### 安全
* `/health/online` 和 `/health/offline` 默认仅允许本机 loopback 地址调用，可通过 `-DconfigServerOnlineOfflineLoopbackOnly=false` 关闭限制

# 1.0.0（2026/01/12）
### 新增
* 第一次发布
