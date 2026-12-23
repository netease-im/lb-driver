package com.netease.nim.lbd;

import com.alibaba.druid.pool.DruidDataSource;
import com.netease.nim.lbd.util.LBDriverUrlParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.EOFException;
import java.net.SocketTimeoutException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.Assert.*;

/**
 * Verifies logical connection cleanup against Druid without adding a Druid dependency to lb-driver.
 */
public class LBConnectionLifecycleTest {

    private static final String VALIDATION_SQL = "select 1";
    private static final String BUSINESS_SQL = "select business_value from regression_table";
    private final SQLException fatalError = new SQLException("injected connection failure", "08S01");
    private final List<LBConnection> connections = new ArrayList<>();
    private Driver previousDriver;
    private TestDriver physicalDriver;
    private ConnectionManager manager;
    private LBDriverUrl url;
    private DruidDataSource dataSource;

    @Before
    public void setUp() throws Exception {
        Field field = LBDriverEnv.class.getDeclaredField("realDriver");
        field.setAccessible(true);
        previousDriver = (Driver) field.get(null);
        physicalDriver = new TestDriver();
        field.set(null, physicalDriver);
        url = LBDriverUrlParser.parseUrl("jdbc:mysql:lb:local://127.0.0.1:6000,127.0.0.2:6000,127.0.0.3:6000/test"
                + "?checkBalanceIntervalSeconds=3600&checkHealthIntervalSeconds=3600", new Properties());
        manager = new ConnectionManager(url, new LocalSqlProxyProvider(url));
    }

    @After
    public void tearDown() throws Exception {
        physicalDriver.statementCloseFailure = false;
        physicalDriver.connectionCloseFailure = false;
        physicalDriver.rollbackFailure = false;
        try {
            if (dataSource != null) {
                dataSource.close();
            }
            for (LBConnection connection : connections) {
                connection.close();
            }
        } finally {
            Field field = LBDriverEnv.class.getDeclaredField("realDriver");
            field.setAccessible(true);
            field.set(null, previousDriver);
        }
    }

    @Test
    public void fatalErrorUnregistersLogicalConnectionBeforeReportingClosed() throws Exception {
        LBConnection connection = newConnection();
        Statement statement = connection.createStatement();
        physicalDriver.queryFailure = fatalError;
        assertSame(fatalError, executeFailure(statement));
        assertTrue(connection.isClosed());
        assertNull(connection.getRealConnection());
        assertEmptyManager();
        connection.close();
        connection.close();
        assertEmptyManager();
        try {
            connection.createStatement();
            fail("closed connection must reject new statements");
        } catch (SQLException expected) {
            assertEquals("08003", expected.getSQLState());
        }
    }

    @Test
    public void nonFatalErrorKeepsLogicalConnectionRegistered() throws Exception {
        LBConnection connection = newConnection();
        Statement statement = connection.createStatement();
        SQLException syntaxError = new SQLException("injected syntax error", "42000");
        physicalDriver.queryFailure = syntaxError;
        assertSame(syntaxError, executeFailure(statement));
        assertFalse(connection.isClosed());
        assertEquals(1, manager.stats().getLogicalCount());
        physicalDriver.queryFailure = null;
        statement.close();
        connection.close();
        assertEmptyManager();
    }

    @Test
    public void fatalErrorOnlyUnregistersAffectedLogicalConnection() throws Exception {
        LBConnection brokenConnection = newConnection();
        LBConnection healthyConnection = newConnection();
        Statement statement = brokenConnection.createStatement();
        physicalDriver.queryFailure = fatalError;
        assertSame(fatalError, executeFailure(statement));
        assertEquals(1, manager.stats().getLogicalCount());
        brokenConnection.close();
        assertEquals(1, manager.stats().getLogicalCount());
        physicalDriver.queryFailure = null;
        try (Statement healthyStatement = healthyConnection.createStatement();
             ResultSet resultSet = healthyStatement.executeQuery(VALIDATION_SQL)) {
            assertTrue(resultSet.next());
        }
        healthyConnection.close();
        assertEmptyManager();
    }

    @Test
    public void fatalErrorInTransactionUnregistersWithoutRollbackOnBrokenConnection() throws Exception {
        LBConnection connection = newConnection();
        connection.setAutoCommit(false);
        Statement statement = connection.createStatement();
        physicalDriver.queryFailure = fatalError;
        assertSame(fatalError, executeFailure(statement));
        assertTrue(connection.isClosed());
        assertEquals(0, physicalDriver.rollbacks);
        assertEmptyManager();
        connection.close();
        assertEmptyManager();
    }

    @Test
    public void statementCloseFailureStillUnregistersAndPreservesFatalError() throws Exception {
        LBConnection connection = newConnection();
        Statement statement = connection.createStatement();
        physicalDriver.queryFailure = fatalError;
        physicalDriver.statementCloseFailure = true;
        assertSame(fatalError, executeFailure(statement));
        assertTrue(connection.isClosed());
        assertEmptyManager();
    }

    @Test
    public void physicalCloseFailureStillUnregistersAndPreservesFatalError() throws Exception {
        LBConnection connection = newConnection();
        Statement statement = connection.createStatement();
        physicalDriver.queryFailure = fatalError;
        physicalDriver.connectionCloseFailure = true;
        assertSame(fatalError, executeFailure(statement));
        assertTrue(connection.isClosed());
        assertEmptyManager();
        connection.close();
        assertEmptyManager();
    }

    @Test
    public void rollbackFailureDuringCloseDoesNotUnregisterTwice() throws Exception {
        LBConnection connection = newConnection();
        connection.setAutoCommit(false);
        connection.createStatement();
        physicalDriver.rollbackFailure = true;
        try {
            connection.close();
            fail("rollback failure should be reported");
        } catch (SQLException expected) {
            assertSame(fatalError, expected);
        }
        assertTrue(connection.isClosed());
        assertEmptyManager();
        connection.close();
        assertEmptyManager();
    }

    @Test
    public void healthyTransactionClosesNormally() throws Exception {
        LBConnection connection = newConnection();
        connection.setAutoCommit(false);
        connection.createStatement();
        connection.close();
        assertTrue(connection.isClosed());
        assertEquals(1, physicalDriver.rollbacks);
        assertEmptyManager();
    }

    @Test
    public void druidCreationValidationFailuresDoNotAccumulateConnections() throws Exception {
        initDataSource(0, false);
        physicalDriver.queryFailure = fatalError;
        for (int i = 0; i < 300; i++) {
            try {
                dataSource.createPhysicalConnection();
                fail("validation must fail");
            } catch (SQLException expected) {
                assertSame(fatalError, expected);
            }
            assertEmptyManager();
        }
        rebalance();
        assertEmptyManager();
    }

    @Test
    public void druidBorrowValidationFailuresDoNotAccumulateConnections() throws Exception {
        initDataSource(1, true);
        for (int i = 0; i < 100; i++) {
            physicalDriver.failNextValidation = true;
            try (Connection connection = dataSource.getConnection()) {
                assertFalse(connection.isClosed());
                assertEquals(1, manager.stats().getLogicalCount());
            }
            assertEquals(1, dataSource.getPoolingCount());
            assertEquals(1, manager.stats().getLogicalCount());
        }
        dataSource.close();
        rebalance();
        assertEmptyManager();
    }

    @Test
    public void druidBusinessSqlRecoversFromProxyDisconnectWithoutLeak() throws Exception {
        assertDruidBusinessFatalRecovery(new SQLException("Communications link failure", "08S01",
                new EOFException("injected proxy exit")));
    }

    @Test
    public void druidBusinessSqlRecoversFromPacketLossSocketTimeoutWithoutLeak() throws Exception {
        assertDruidBusinessFatalRecovery(new SQLException("socket read timed out", "HY000",
                new SocketTimeoutException("injected packet loss")));
    }

    @Test
    public void druidBusinessSqlRecoversFromOceanBaseFatalErrorWithoutLeak() throws Exception {
        assertDruidBusinessFatalRecovery(new SQLException("NO ALIVE DATASOURCE", "HY000", -8001));
    }

    @Test
    public void statementTimeoutWithoutConnectionFailureKeepsDruidConnectionUsable() throws Exception {
        initDataSource(1, true);
        SQLException timeout = new SQLTimeoutException("statement execution exceeded limit", "HYT00");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            physicalDriver.businessFailure = timeout;
            try {
                statement.executeQuery(BUSINESS_SQL);
                fail("statement must report its execution timeout");
            } catch (SQLException actual) {
                assertSame(timeout, actual);
            } finally {
                physicalDriver.businessFailure = null;
            }
            assertFalse(connection.isClosed());
            assertEquals(1, manager.stats().getLogicalCount());
            try (ResultSet result = statement.executeQuery(BUSINESS_SQL)) {
                assertTrue(result.next());
            }
        }
        dataSource.close();
        assertEmptyManager();
    }

    private void assertDruidBusinessFatalRecovery(SQLException failure) throws Exception {
        initDataSource(1, true);
        for (int round = 0; round < 20; round++) {
            try (Connection broken = dataSource.getConnection();
                 Connection healthy = dataSource.getConnection();
                 Statement statement = broken.createStatement()) {
                broken.setAutoCommit(false);
                try (ResultSet beforeFailure = statement.executeQuery(BUSINESS_SQL)) {
                    assertTrue(beforeFailure.next());
                }
                physicalDriver.businessFailure = failure;
                try {
                    statement.executeQuery(BUSINESS_SQL);
                    fail("business SQL must observe the injected fatal failure");
                } catch (SQLException actual) {
                    assertSame(failure, actual);
                } finally {
                    physicalDriver.businessFailure = null;
                }
                assertEquals("fatal unregisters only the affected logical connection", 1,
                        manager.stats().getLogicalCount());
                assertThrows(SQLException.class, () -> broken.commit());
                broken.close();
                broken.close();
                assertEquals("repeated cleanup must not decrement twice", 1, manager.stats().getLogicalCount());
                try (Statement healthyStatement = healthy.createStatement();
                     ResultSet result = healthyStatement.executeQuery(BUSINESS_SQL)) {
                    assertTrue(result.next());
                }
            }
            try (Connection recovered = dataSource.getConnection();
                 Statement statement = recovered.createStatement();
                 ResultSet result = statement.executeQuery(BUSINESS_SQL)) {
                assertTrue(result.next());
            }
            LbdStats snapshot = manager.stats();
            assertEquals("all leases returned", 0, dataSource.getActiveCount());
            assertEquals("no orphan logical registration", dataSource.getPoolingCount(), snapshot.getLogicalCount());
            // Druid 1.2.28 may cache a validation Statement in DruidStatementConnection.
            // It can legitimately pin a physical connection while the logical connection remains pooled.
            assertTrue(snapshot.getUsingCount() <= snapshot.getLogicalCount());
            int nodeTotal = 0;
            int nodeUsing = 0;
            for (LbdStats.SqlProxyStats node : snapshot.getStatsList()) {
                nodeTotal += node.getIdle() + node.getUsing();
                nodeUsing += node.getUsing();
            }
            assertEquals(snapshot.getTotalCount(), nodeTotal);
            assertEquals(snapshot.getUsingCount(), nodeUsing);
            assertEquals("every open physical connection has a pool owner or is a probe",
                    snapshot.getTotalCount() + 3, physicalDriver.opened.get() - physicalDriver.closed.get());
        }
        dataSource.close();
        assertEmptyManager();
    }

    private LBConnection newConnection() throws SQLException {
        LBConnection connection = new LBConnection(manager, url);
        connections.add(connection);
        return connection;
    }

    private SQLException executeFailure(Statement statement) throws SQLException {
        try {
            statement.executeQuery(VALIDATION_SQL);
            fail("query must fail");
            return null;
        } catch (SQLException expected) {
            return expected;
        }
    }

    private void assertEmptyManager() throws Exception {
        LbdStats stats = manager.stats();
        assertEquals("logical count", 0, stats.getLogicalCount());
        assertEquals("using count", 0, stats.getUsingCount());
        // Idle connections in other proxy pools can be reclaimed by subsequent balance ticks.
        for (int i = 0; i < 3; i++) {
            rebalance();
        }
        assertEquals("physical count", 0, manager.stats().getTotalCount());
        // Three dedicated health-check connections are outside the business pool counters.
        assertEquals("open physical connections", 3, physicalDriver.opened.get() - physicalDriver.closed.get());
    }

    private void rebalance() throws Exception {
        Method method = ConnectionManager.class.getDeclaredMethod("rebalance");
        method.setAccessible(true);
        method.invoke(manager);
    }

    private void initDataSource(int initialSize, boolean testOnBorrow) throws SQLException {
        dataSource = new DruidDataSource();
        dataSource.setDriver(new TestDriver() {
            @Override
            public Connection connect(String ignoredUrl, Properties ignoredInfo) throws SQLException {
                return newConnection();
            }
        });
        dataSource.setUrl(url.getUrl());
        dataSource.setInitialSize(initialSize);
        dataSource.setMinIdle(0);
        dataSource.setMaxActive(2);
        dataSource.setMaxWait(2000);
        dataSource.setTestOnBorrow(testOnBorrow);
        dataSource.setTestWhileIdle(false);
        dataSource.setValidationQuery(VALIDATION_SQL);
        dataSource.init();
    }

    private class TestDriver implements Driver {
        private SQLException queryFailure;
        private boolean failNextValidation;
        private boolean statementCloseFailure;
        private boolean connectionCloseFailure;
        private boolean rollbackFailure;
        private final AtomicInteger opened = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private volatile SQLException businessFailure;
        private int rollbacks;

        @Override
        public Connection connect(String ignoredUrl, Properties ignoredInfo) throws SQLException {
            opened.incrementAndGet();
            AtomicBoolean connectionClosed = new AtomicBoolean();
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return createStatement();
                            case "getAutoCommit":
                                return autoCommit.get();
                            case "setAutoCommit":
                                autoCommit.set((Boolean) args[0]);
                                return null;
                            case "rollback":
                                rollbacks++;
                                if (rollbackFailure) {
                                    throw fatalError;
                                }
                                return null;
                            case "isClosed":
                                return connectionClosed.get();
                            case "close":
                                if (connectionClosed.compareAndSet(false, true)) {
                                    closed.incrementAndGet();
                                }
                                if (connectionCloseFailure) {
                                    throw new SQLException("injected physical close failure");
                                }
                                return null;
                            default:
                                return null;
                        }
                    });
        }

        private Statement createStatement() {
            return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        if ("executeQuery".equals(method.getName())) {
                            if (BUSINESS_SQL.equals(args[0]) && businessFailure != null) {
                                throw businessFailure;
                            }
                            if (VALIDATION_SQL.equals(args[0])) {
                                if (queryFailure != null) {
                                    throw queryFailure;
                                }
                                if (failNextValidation) {
                                    failNextValidation = false;
                                    throw fatalError;
                                }
                            }
                            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                                    (resultSet, resultMethod, resultArgs) -> {
                                        if ("next".equals(resultMethod.getName())) {
                                            return true;
                                        }
                                        return null;
                                    });
                        }
                        if ("close".equals(method.getName()) && statementCloseFailure) {
                            throw new SQLException("injected statement close failure");
                        }
                        return null;
                    });
        }

        @Override
        public boolean acceptsURL(String ignoredUrl) {
            return true;
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String ignoredUrl, Properties ignoredInfo) {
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
}
