package com.netease.nim.lbd;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** JDBC backend with observable physical ownership, close counts and per-node faults. */
public final class TrackingJdbcDriver implements Driver {
    private final List<Physical> connections = new CopyOnWriteArrayList<>();
    private final Map<String, SQLException> failures = new ConcurrentHashMap<>();

    public void failHost(String host, SQLException failure) {
        if (failure == null) {
            failures.remove(host);
        } else {
            failures.put(host, failure);
        }
    }

    public int openCount(String host) {
        int count = 0;
        for (Physical physical : connections) {
            if (!physical.closed.get() && (host == null || host.equals(physical.host))) {
                count++;
            }
        }
        return count;
    }

    public int openedCount() {
        return connections.size();
    }

    public void closeAll() throws SQLException {
        for (Physical physical : connections) {
            physical.connection.close();
        }
    }

    public void assertNoRepeatedPhysicalClose() {
        for (Physical physical : connections) {
            if (physical.closeCalls.get() > 1) {
                throw new AssertionError("physical connection closed repeatedly: " + physical.host);
            }
        }
    }

    @Override
    public Connection connect(String url, Properties properties) throws SQLException {
        // LBDriverEnv is static. Earlier test fixtures may still have daemon health checks;
        // never let those managers create physical handles in this fixture's accounting.
        if (!acceptsURL(url)) {
            throw new SQLException("JDBC URL belongs to another test fixture", "08001");
        }
        String host = url.substring(url.indexOf("//") + 2, url.indexOf('/', url.indexOf("//") + 2));
        checkFailure(host);
        Physical physical = new Physical(host);
        connections.add(physical);
        return physical.connection;
    }

    private void checkFailure(String host) throws SQLException {
        SQLException failure = failures.get(host);
        if (failure != null) {
            throw failure;
        }
    }

    private final class Physical {
        private final String host;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private boolean autoCommit = true;
        private final Connection connection;

        private Physical(String host) {
            this.host = host;
            connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if ("close".equals(name)) {
                            closeCalls.incrementAndGet();
                            closed.set(true);
                            return null;
                        }
                        if ("isClosed".equals(name)) {
                            return closed.get();
                        }
                        if (closed.get()) {
                            throw new SQLException("physical connection is closed", "08003");
                        }
                        checkFailure(host);
                        switch (name) {
                            case "createStatement":
                                return statement();
                            case "getAutoCommit":
                                return autoCommit;
                            case "setAutoCommit":
                                autoCommit = (Boolean) args[0];
                                return null;
                            case "commit":
                            case "rollback":
                                return null;
                            case "isValid":
                                return true;
                            default:
                                throw new UnsupportedOperationException(name);
                        }
                    });
        }

        private Statement statement() {
            AtomicBoolean statementClosed = new AtomicBoolean();
            return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Statement.class}, (proxy, method, args) -> {
                        if ("close".equals(method.getName())) {
                            statementClosed.set(true);
                            return null;
                        }
                        if (statementClosed.get()) {
                            throw new SQLException("statement is closed");
                        }
                        if (closed.get()) {
                            throw new SQLException("physical connection is closed", "08003");
                        }
                        checkFailure(host);
                        if ("executeQuery".equals(method.getName())) {
                            AtomicBoolean next = new AtomicBoolean(true);
                            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                                    (result, resultMethod, resultArgs) -> {
                                        if ("next".equals(resultMethod.getName())) {
                                            return next.getAndSet(false);
                                        }
                                        if ("close".equals(resultMethod.getName())) {
                                            return null;
                                        }
                                        throw new UnsupportedOperationException(resultMethod.getName());
                                    });
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    public boolean acceptsURL(String url) {
        return url != null && url.startsWith("jdbc:mysql://") && url.endsWith("/lifecycle_regression");
    }
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties properties) {
        return new DriverPropertyInfo[0];
    }
    public int getMajorVersion() {
        return 1;
    }
    public int getMinorVersion() {
        return 0;
    }
    public boolean jdbcCompliant() {
        return false;
    }
    public Logger getParentLogger() {
        return Logger.getGlobal();
    }
}
