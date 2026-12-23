package com.netease.nim.lbd;

import com.netease.nim.lbd.util.LBDriverUrlParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class ConnectionManagerDuplicateProxyTest {
    private Driver previousDriver;
    private final TestDriver driver = new TestDriver();
    private ConnectionManager manager;
    private LBDriverUrl url;

    @Before
    public void setUp() throws Exception {
        Field field = LBDriverEnv.class.getDeclaredField("realDriver");
        field.setAccessible(true);
        previousDriver = (Driver) field.get(null);
        field.set(null, driver);
        url = LBDriverUrlParser.parseUrl(
                "jdbc:mysql:lb:local://127.0.0.1:6000,127.0.0.1:6000/test"
                + "?checkBalanceIntervalSeconds=3600&checkHealthIntervalSeconds=3600", new Properties());
    }

    @After
    public void tearDown() throws Exception {
        try {
            if (manager != null) {
                Field pools = ConnectionManager.class.getDeclaredField("poolMap");
                pools.setAccessible(true);
                for (Object pool : ((Map<?, ?>) pools.get(manager)).values()) {
                    Field probe = pool.getClass().getDeclaredField("checkReadableConnection");
                    probe.setAccessible(true);
                    RealConnection connection = (RealConnection) probe.get(pool);
                    if (connection != null) {
                        connection.close();
                    }
                }
            }
        } finally {
            Field field = LBDriverEnv.class.getDeclaredField("realDriver");
            field.setAccessible(true);
            field.set(null, previousDriver);
        }
    }

    @Test
    public void duplicateLocalAddressesDoNotLeaveOrphanConnections() throws Exception {
        manager = new ConnectionManager(url, new LocalSqlProxyProvider(url));
        assertBorrowReturnAndClose();
    }

    @Test
    public void duplicateProviderAddressesDoNotLeaveOrphanConnections() throws Exception {
        SqlProxyProvider provider = new SqlProxyProvider() {
            public List<SqlProxy> load() {
                return Arrays.asList(new SqlProxy("127.0.0.1", 6000), new SqlProxy("127.0.0.1", 6000));
            }
            public void addSqlProxyCallback(SqlProxyCallback callback) {
            }
        };
        manager = new ConnectionManager(url, provider);
        assertBorrowReturnAndClose();
    }

    @Test
    public void duplicateCallbackAddressesAreProbedOnlyOnce() {
        final SqlProxyCallback[] callback = new SqlProxyCallback[1];
        SqlProxyProvider provider = new SqlProxyProvider() {
            public List<SqlProxy> load() {
                return Arrays.asList(new SqlProxy("127.0.0.1", 6000));
            }
            public void addSqlProxyCallback(SqlProxyCallback value) {
                callback[0] = value;
            }
        };
        manager = new ConnectionManager(url, provider);
        int openedBefore = driver.opened.get();
        callback[0].add(Arrays.asList(new SqlProxy("127.0.0.2", 6000), new SqlProxy("127.0.0.2", 6000)));
        assertEquals(1, driver.opened.get() - openedBefore);
        assertEquals(2, manager.stats().getStatsList().size());
        assertEquals(1, driver.opened.get() - driver.closed.get());
    }

    private void assertBorrowReturnAndClose() throws Exception {
        LBConnection first = new LBConnection(manager, url);
        LBConnection second = new LBConnection(manager, url);
        RealConnection firstPhysical = null;
        RealConnection secondPhysical = null;
        try {
            firstPhysical = manager.getConnection();
            secondPhysical = manager.getConnection();
            assertNotSame(firstPhysical, secondPhysical);
        } finally {
            if (firstPhysical != null) {
                manager.returnConnection(firstPhysical);
            }
            if (secondPhysical != null) {
                manager.returnConnection(secondPhysical);
            }
            first.close();
            second.close();
        }
        LbdStats stats = manager.stats();
        assertEquals(0, stats.getLogicalCount());
        assertEquals(0, stats.getTotalCount());
        assertEquals(0, stats.getUsingCount());
        assertEquals(1, stats.getStatsList().size());
        assertEquals(0, stats.getStatsList().get(0).getUsing());
        assertEquals(0, stats.getStatsList().get(0).getIdle());
        assertEquals("only the dedicated health probe remains", 1, driver.opened.get() - driver.closed.get());
    }

    private static final class TestDriver implements Driver {
        private final AtomicInteger opened = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();

        public Connection connect(String url, Properties properties) {
            opened.incrementAndGet();
            AtomicBoolean isClosed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("createStatement".equals(method.getName())) {
                            return statement();
                        }
                        if ("close".equals(method.getName())) {
                            if (isClosed.compareAndSet(false, true)) {
                                closed.incrementAndGet();
                            }
                            return null;
                        }
                        if ("isClosed".equals(method.getName())) {
                            return isClosed.get();
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        private Statement statement() {
            return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        if ("executeQuery".equals(method.getName())) {
                            return resultSet();
                        }
                        if ("close".equals(method.getName())) {
                            return null;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        private ResultSet resultSet() {
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        if ("next".equals(method.getName())) {
                            return true;
                        }
                        if ("close".equals(method.getName())) {
                            return null;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        public boolean acceptsURL(String url) {
            return true;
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
}
