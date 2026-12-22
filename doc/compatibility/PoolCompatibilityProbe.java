import com.netease.nim.lbd.*;
import com.netease.nim.lbd.util.LBDriverUrlParser;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;

import javax.sql.DataSource;

/** Standalone, fake-backend probe. Requires lb-driver and the selected pool on the classpath. */
public class PoolCompatibilityProbe {
    private static final String VALIDATION_SQL = "SELECT 1";
    private static final String BUSINESS_SQL = "SELECT 42";
    private static final String URL =
            "jdbc:mysql:lb:local://127.0.0.1:6000,127.0.0.2:6000,127.0.0.3:6000/compat_probe"
                    + "?checkHealthIntervalSeconds=3600&checkBalanceIntervalSeconds=3600";
    private static final AtomicInteger remainingValidationFailures = new AtomicInteger();
    private static final AtomicInteger injected = new AtomicInteger();
    private static final AtomicInteger healthyStatements = new AtomicInteger();
    private static final AtomicInteger opened = new AtomicInteger();
    private static final AtomicInteger closed = new AtomicInteger();
    private static final AtomicInteger commitsRejected = new AtomicInteger();
    private static volatile String scenario;
    private static volatile String errorKind;
    private static volatile boolean defaultValidation;

    private static SQLException failure() {
        if ("ob".equals(errorKind)) {
            return new SQLException("NO ALIVE DATASOURCE", "HY000", -8001);
        }
        return new SQLException("injected communications failure", "08S01");
    }

    private static boolean takeValidationFailure() {
        for (; ; ) {
            int count = remainingValidationFailures.get();
            if (count == 0) {
                return false;
            }
            if (remainingValidationFailures.compareAndSet(count, count - 1)) {
                injected.incrementAndGet();
                return true;
            }
        }
    }

    public static class PhysicalDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) {
            opened.incrementAndGet();
            AtomicBoolean isClosed = new AtomicBoolean();
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            return (Connection)
                    Proxy.newProxyInstance(
                            getClass().getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (proxy, method, args) -> {
                                switch (method.getName()) {
                                    case "createStatement":
                                        return statement(null, false);
                                    case "prepareStatement":
                                        return statement((String) args[0], true);
                                    case "getAutoCommit":
                                        return autoCommit.get();
                                    case "setAutoCommit":
                                        autoCommit.set((Boolean) args[0]);
                                        return null;
                                    case "isClosed":
                                        return isClosed.get();
                                    case "isValid":
                                        if (defaultValidation && takeValidationFailure()) {
                                            return false;
                                        }
                                        return !isClosed.get();
                                    case "close":
                                        if (isClosed.compareAndSet(false, true)) {
                                            closed.incrementAndGet();
                                        }
                                        return null;
                                    case "getTransactionIsolation":
                                        return Connection.TRANSACTION_READ_COMMITTED;
                                    case "toString":
                                        return "FakePhysicalConnection";
                                    case "hashCode":
                                        return System.identityHashCode(proxy);
                                    case "equals":
                                        return proxy == args[0];
                                    default:
                                        return defaultValue(method.getReturnType());
                                }
                            });
        }

        private Object statement(String preparedSql, boolean prepared) {
            AtomicBoolean statementClosed = new AtomicBoolean();
            Class<?> type = prepared ? PreparedStatement.class : Statement.class;
            return Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {type},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if (name.startsWith("execute")) {
                            String sql = preparedSql;
                            if (args != null && args.length > 0 && args[0] instanceof String) {
                                sql = (String) args[0];
                            }
                            if (BUSINESS_SQL.equals(sql) && "business".equals(scenario)) {
                                injected.incrementAndGet();
                                throw failure();
                            }
                            if (VALIDATION_SQL.equals(sql) && takeValidationFailure()) {
                                throw failure();
                            }
                            if (BUSINESS_SQL.equals(sql)) {
                                healthyStatements.incrementAndGet();
                            }
                            if (name.equals("executeQuery")) {
                                return resultSet();
                            }
                            if (name.equals("execute")) {
                                return true;
                            }
                            return defaultValue(method.getReturnType());
                        }
                        if (name.equals("close")) {
                            statementClosed.set(true);
                            return null;
                        }
                        if (name.equals("isClosed")) {
                            return statementClosed.get();
                        }
                        return defaultValue(method.getReturnType());
                    });
        }

        @Override
        public boolean acceptsURL(String url) {
            return true;
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }

    private static Object resultSet() {
        AtomicBoolean first = new AtomicBoolean(true);
        return Proxy.newProxyInstance(
                PoolCompatibilityProbe.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("next")) {
                        return first.getAndSet(false);
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        return null;
    }

    private static Object call(Object target, String method, Object value) throws Exception {
        Class<?> type =
                value instanceof Boolean
                        ? boolean.class
                        : value instanceof Integer
                                ? int.class
                                : value instanceof Long ? long.class : String.class;
        try {
            return target.getClass().getMethod(method, type).invoke(target, value);
        } catch (InvocationTargetException ex) {
            throw (Exception) ex.getCause();
        }
    }

    private static DataSource newPool(String kind) throws Exception {
        Object ds;
        if (kind.equals("hikari")) {
            ds = Class.forName("com.zaxxer.hikari.HikariDataSource").newInstance();
            call(ds, "setDriverClassName", LBDriver.class.getName());
            call(ds, "setJdbcUrl", URL);
            call(ds, "setMaximumPoolSize", 2);
            call(ds, "setMinimumIdle", 0);
            call(ds, "setConnectionTimeout", 1000L);
            call(ds, "setValidationTimeout", 500L);
            call(ds, "setInitializationFailTimeout", -1L);
            if (!defaultValidation) {
                call(ds, "setConnectionTestQuery", VALIDATION_SQL);
            }
        } else if (kind.equals("c3p0")) {
            ds = Class.forName("com.mchange.v2.c3p0.ComboPooledDataSource").newInstance();
            call(ds, "setDriverClass", LBDriver.class.getName());
            call(ds, "setJdbcUrl", URL);
            call(ds, "setMaxPoolSize", 2);
            call(ds, "setMinPoolSize", 0);
            call(ds, "setInitialPoolSize", 0);
            call(ds, "setAcquireIncrement", 1);
            call(ds, "setCheckoutTimeout", 1000);
            call(ds, "setAcquireRetryAttempts", 1);
            call(ds, "setAcquireRetryDelay", 10);
            call(ds, "setTestConnectionOnCheckout", true);
            if (!defaultValidation) {
                call(ds, "setPreferredTestQuery", VALIDATION_SQL);
            }
        } else {
            String clazz =
                    kind.equals("dbcp1")
                            ? "org.apache.commons.dbcp.BasicDataSource"
                            : kind.equals("dbcp2")
                                    ? "org.apache.commons.dbcp2.BasicDataSource"
                                    : kind.equals("tomcat")
                                            ? "org.apache.tomcat.jdbc.pool.DataSource"
                                            : "com.alibaba.druid.pool.DruidDataSource";
            ds = Class.forName(clazz).newInstance();
            call(ds, "setDriverClassName", LBDriver.class.getName());
            call(ds, "setUrl", URL);
            call(ds, "setInitialSize", 0);
            call(ds, "setMinIdle", 0);
            if (kind.equals("dbcp2")) {
                call(ds, "setMaxTotal", 2);
                call(ds, "setMaxWaitMillis", 1000L);
            } else {
                call(ds, "setMaxActive", 2);
                call(
                        ds,
                        "setMaxWait",
                        kind.equals("druid") || kind.equals("dbcp1") ? (Object) 1000L : 1000);
            }
            call(ds, "setTestOnBorrow", true);
            call(ds, "setTestOnReturn", false);
            call(ds, "setTestWhileIdle", false);
            if (kind.equals("tomcat")) {
                call(ds, "setValidationInterval", 0L);
                call(ds, "setTestOnConnect", true);
                call(ds, "setJmxEnabled", false);
            }
            if (!defaultValidation) {
                call(ds, "setValidationQuery", VALIDATION_SQL);
            }
        }
        return (DataSource) ds;
    }

    private static void poolClose(DataSource ds) throws Exception {
        try {
            ds.getClass().getMethod("close").invoke(ds);
        } catch (InvocationTargetException ex) {
            throw (Exception) ex.getCause();
        }
    }

    private static void rebalance(ConnectionManager manager) throws Exception {
        Method method = ConnectionManager.class.getDeclaredMethod("rebalance");
        method.setAccessible(true);
        for (int i = 0; i < 30; i++) {
            method.invoke(manager);
        }
    }

    public static void main(String[] args) throws Exception {
        String pool = args[0];
        scenario = args[1];
        errorKind = args.length > 2 ? args[2] : "08";
        defaultValidation = args.length > 3 && (args[3].equals("default") || args[3].equals("jdbc4"));
        System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", "0");
        new LBDriver();
        Field driver = LBDriverEnv.class.getDeclaredField("realDriver");
        driver.setAccessible(true);
        driver.set(null, new PhysicalDriver());
        LBContainer container =
                LBContainerFactory.getInstance()
                        .get(LBDriverUrlParser.parseUrl(URL, new Properties()));
        Field field = LBContainer.class.getDeclaredField("connectionManager");
        field.setAccessible(true);
        ConnectionManager manager = (ConnectionManager) field.get(container);
        DataSource ds = null;
        int rounds = scenario.equals("creation") ? 3 : 20;
        try {
            if (!scenario.equals("creation")) {
                ds = newPool(pool);
                try (Connection connection = ds.getConnection()) {}
            }
            for (int i = 0; i < rounds; i++) {
                if (pool.equals("hikari")) {
                    Thread.sleep(3);
                }
                if (scenario.equals("creation")) {
                    ds = newPool(pool);
                    remainingValidationFailures.set(1);
                } else if (scenario.equals("borrow")) {
                    remainingValidationFailures.set(1);
                    Thread.sleep(3);
                }
                try (Connection connection = ds.getConnection()) {
                    if (scenario.equals("business")) {
                        connection.setAutoCommit(false);
                        try (Statement statement = connection.createStatement()) {
                            statement.executeQuery(BUSINESS_SQL);
                        } catch (SQLException expected) {
                            try {
                                connection.commit();
                            } catch (SQLException rejected) {
                                commitsRejected.incrementAndGet();
                            }
                        }
                    } else if (!scenario.equals("creation")) {
                        try (Statement statement = connection.createStatement();
                                ResultSet result = statement.executeQuery(BUSINESS_SQL)) {
                            if (!result.next()) {
                                throw new AssertionError("healthy query failed");
                            }
                        }
                    }
                } catch (SQLException expected) {
                    if (scenario.equals("borrow") && remainingValidationFailures.get() != 0) {
                        throw expected;
                    }
                }
                if (scenario.equals("creation")) {
                    poolClose(ds);
                    ds = null;
                }
            }
        } finally {
            if (ds != null) {
                poolClose(ds);
            }
        }
        // Pools such as HikariCP/c3p0 close delegates asynchronously.
        long deadline = System.currentTimeMillis() + 2000;
        while (manager.stats().getLogicalCount() != 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        rebalance(manager);
        LbdStats stats = manager.stats();
        System.out.println(
                "RESULT pool="
                        + pool
                        + " scenario="
                        + scenario
                        + " error="
                        + errorKind
                        + " validation="
                        + (defaultValidation ? "default" : "sql")
                        + " injected="
                        + injected.get()
                        + " commitsRejected="
                        + commitsRejected.get()
                        + " healthyQueries="
                        + healthyStatements.get()
                        + " logical="
                        + stats.getLogicalCount()
                        + " physical="
                        + stats.getTotalCount()
                        + " actualOpen="
                        + (opened.get() - closed.get()));
        System.exit(0);
    }
}
