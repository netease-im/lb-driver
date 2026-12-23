package com.netease.nim.lbd;

import com.netease.nim.lbd.test.MockConfigServer;
import com.netease.nim.lbd.util.LBDriverUrlParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.EOFException;
import java.lang.reflect.Field;
import java.net.SocketTimeoutException;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** Shared 1.0.2/1.1.0 regression: real polling/provider/manager/logical SQL, simulated physical JDBC. */
public class RemoteConnectionLifecycleTest {
    private static final String A = "127.0.0.1:6000";
    private static final String B = "127.0.0.2:6000";
    private final List<Session> sessions = new ArrayList<>();
    private TrackingJdbcDriver driver;
    private Driver previousDriver;
    private MockConfigServer server;
    private RemoteSqlProxyProvider provider;
    private ConnectionManager manager;
    private LBDriverUrl url;

    @Before
    public void setUp() throws Exception {
        Field field = field(LBDriverEnv.class, "realDriver");
        previousDriver = (Driver) field.get(null);
        driver = new TrackingJdbcDriver();
        field.set(null, driver);
        server = new MockConfigServer();
        server.setAffinityPolicyField("default");
    }

    @After
    public void tearDown() throws Exception {
        try {
            if (provider != null) {
                // Detach callbacks before stopping HTTP; old 1.0.2 has no executor field or close API.
                List<?> callbacks = (List<?>) field(RemoteSqlProxyProvider.class, "callbackList").get(provider);
                synchronized (callbacks) {
                    callbacks.clear();
                }
                try {
                    ScheduledExecutorService executor = (ScheduledExecutorService)
                            field(RemoteSqlProxyProvider.class, "refreshExecutor").get(provider);
                    executor.shutdownNow();
                    assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
                } catch (NoSuchFieldException oldVersion) {
                    // 1.0.2 owns a daemon scheduler without retaining a shutdown handle.
                }
            }
            if (manager != null) {
                freeze("healthCheckStatus");
                freeze("rebalanceStatus");
            }
            for (Session session : sessions) {
                session.close();
            }
            driver.closeAll();
        } finally {
            if (server != null) {
                server.stop();
            }
            field(LBDriverEnv.class, "realDriver").set(null, previousDriver);
        }
    }

    @Test
    public void pollingExpansionAndShrinkDrainIdleButPreserveInFlightTransaction() throws Exception {
        start(A);
        Session first = openSession();
        assertEquals(A, first.host());
        server.setAffinityList(A, B, B);
        awaitOnline(A, B);
        List<Session> held = holdSessions(6);
        assertEquals(new HashSet<>(Arrays.asList(A, B)), hosts(held));
        Session retained = find(held, B);
        for (Session session : held) {
            if (session != retained) {
                session.releasePhysical();
            }
        }
        await("B has idle business connections", () -> stats(B) != null && stats(B).getIdle() > 0);
        server.setAffinityList(A);
        awaitOnline(A);
        await("B idle is drained but in-flight transaction remains", () -> {
            LbdStats.SqlProxyStats stats = stats(B);
            return stats != null && stats.getIdle() == 0 && stats.getUsing() == 1;
        });
        assertEquals("one in-flight connection and one dedicated probe", 2, driver.openCount(B));
        retained.query();
        retained.connection.commit();
        retained.close();
        await("removed B physically closes its business connection and probe", () -> driver.openCount(B) == 0);
        assertTrafficOnly(A);
        first.close();
        for (Session session : held) {
            session.close();
        }
        assertAllBusinessClosed(1);
    }

    @Test
    public void replacingAllAddressesAddsNewNodeBeforeRetiringOldNode() throws Exception {
        start(A);
        Session oldTransaction = openSession();
        server.setAffinityList(B);
        awaitOnline(B);
        oldTransaction.query();
        oldTransaction.connection.commit();
        oldTransaction.close();
        await("retired node has no physical sockets", () -> driver.openCount(A) == 0);
        assertTrafficOnly(B);
        assertAllBusinessClosed(1);
    }

    @Test
    public void emptyAndFailedConfigResponsesKeepLastGoodNodesThenRecover() throws Exception {
        start(A);
        Session connection = openSession();
        int requests = server.getRequests().size();
        server.setAffinityList();
        await("driver polls empty configuration", () -> server.getRequests().size() > requests);
        assertOnline(A);
        connection.query();
        int failedRequests = server.getRequests().size();
        server.setStatusCode(503);
        await("driver polls unavailable config-server", () -> server.getRequests().size() > failedRequests);
        assertOnline(A);
        connection.query();
        server.setAffinityList(B);
        server.setStatusCode(200);
        awaitOnline(B);
        connection.close();
        await("old node completely drains after config-server recovers", () -> driver.openCount(A) == 0);
        assertTrafficOnly(B);
        assertAllBusinessClosed(1);
    }

    @Test
    public void repeatedExpansionAndShrinkDoNotAccumulatePhysicalConnections() throws Exception {
        start(A);
        for (int round = 0; round < 2; round++) {
            server.setAffinityList(B, A, B);
            awaitOnline(A, B);
            List<Session> held = holdSessions(6);
            assertEquals(new HashSet<>(Arrays.asList(A, B)), hosts(held));
            for (Session session : held) {
                session.close();
            }
            server.setAffinityList(A, A);
            awaitOnline(A);
            await("B resources reclaimed on every shrink", () -> driver.openCount(B) == 0);
            assertAllBusinessClosed(1);
        }
    }

    @Test
    public void proxyDownIsDetectedAndExistingSqlFailsWithoutLogicalLeak() throws Exception {
        faultAndRecover(new SQLException("Communications link failure", "08S01", new EOFException("proxy exited")));
    }

    @Test
    public void packetLossReadTimeoutIsDetectedAndRecoversWithoutLogicalLeak() throws Exception {
        faultAndRecover(new SQLException("socket read timed out", "HY000", new SocketTimeoutException("injected packet loss")));
    }

    private void faultAndRecover(SQLException failure) throws Exception {
        start(A, B);
        List<Session> held = holdSessions(2);
        Session broken = find(held, B);
        Session healthy = find(held, A);
        driver.failHost(B, failure);
        try {
            broken.query();
            fail("existing SQL must observe the injected failure");
        } catch (SQLException actual) {
            assertSame(failure, actual);
        }
        assertTrue(broken.connection.isClosed());
        assertEquals("only the healthy logical connection remains", 1, manager.stats().getLogicalCount());
        assertThrows(SQLException.class, () -> broken.connection.commit());
        broken.close();
        broken.close();
        assertEquals(1, manager.stats().getLogicalCount());
        await("health check excludes the failed proxy", () -> stats(B) != null && !stats(B).isReachable());
        await("all failed-proxy sockets are actively closed", () -> driver.openCount(B) == 0);
        healthy.query();
        assertTrafficOnly(A);
        healthy.close();
        driver.failHost(B, null);
        await("health check restores recovered proxy", () -> stats(B) != null && stats(B).isReachable());
        List<Session> recovered = holdSessions(6);
        assertEquals(new HashSet<>(Arrays.asList(A, B)), hosts(recovered));
        for (Session session : recovered) {
            session.close();
        }
        assertAllBusinessClosed(2);
    }

    private void start(String... nodes) throws Exception {
        server.setAffinityList(nodes);
        url = LBDriverUrlParser.parseUrl("jdbc:mysql:lb:remote://127.0.0.1:" + server.getPort()
                + "/lifecycle_regression?configServerSchema=test&configServerTimeout=1000&checkHealthIntervalSeconds=1&checkBalanceIntervalSeconds=1",
                new Properties());
        provider = new RemoteSqlProxyProvider(url);
        manager = new ConnectionManager(url, provider);
    }

    private Session openSession() throws Exception {
        LBConnection connection = new LBConnection(manager, url);
        Session session = new Session(connection);
        sessions.add(session);
        connection.setAutoCommit(false);
        session.statement = connection.createStatement();
        session.query();
        return session;
    }

    private List<Session> holdSessions(int count) throws Exception {
        List<Session> held = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            held.add(openSession());
        }
        return held;
    }

    private void assertTrafficOnly(String host) throws Exception {
        for (int i = 0; i < 10; i++) {
            Session session = openSession();
            try {
                assertEquals(host, session.host());
            } finally {
                session.close();
            }
        }
    }

    private void assertAllBusinessClosed(int probes) throws Exception {
        await("logical/physical counts and per-node accounting return to baseline", () -> {
            LbdStats snapshot = manager.stats();
            int using = 0;
            int total = 0;
            for (LbdStats.SqlProxyStats stats : snapshot.getStatsList()) {
                using += stats.getUsing();
                total += stats.getUsing() + stats.getIdle();
            }
            assertEquals("node total agrees with manager", snapshot.getTotalCount(), total);
            assertEquals("node using agrees with manager", snapshot.getUsingCount(), using);
            assertTrue(snapshot.getLogicalCount() >= 0);
            return snapshot.getLogicalCount() == 0 && total == 0 && using == 0 && driver.openCount(null) == probes;
        });
        driver.assertNoRepeatedPhysicalClose();
    }

    private void awaitOnline(String... nodes) throws Exception {
        Set<String> expected = new HashSet<>(Arrays.asList(nodes));
        await("online nodes converge to " + expected, () -> online().equals(expected)
                && expected.equals(new HashSet<>(strings(provider.load()))));
    }

    private void assertOnline(String... nodes) {
        assertEquals(new HashSet<>(Arrays.asList(nodes)), online());
    }

    private Set<String> online() {
        Set<String> result = new HashSet<>();
        for (LbdStats.SqlProxyStats stats : manager.stats().getStatsList()) {
            if (stats.isOnline()) {
                result.add(stats.getSqlProxy().toString());
            }
        }
        return result;
    }

    private LbdStats.SqlProxyStats stats(String host) {
        for (LbdStats.SqlProxyStats stats : manager.stats().getStatsList()) {
            if (host.equals(stats.getSqlProxy().toString())) {
                return stats;
            }
        }
        return null;
    }

    private static List<String> strings(List<SqlProxy> proxies) {
        List<String> result = new ArrayList<>();
        for (SqlProxy proxy : proxies) {
            result.add(proxy.toString());
        }
        return result;
    }

    private static Set<String> hosts(List<Session> sessions) {
        Set<String> result = new HashSet<>();
        for (Session session : sessions) {
            result.add(session.host());
        }
        return result;
    }

    private static Session find(List<Session> sessions, String host) {
        for (Session session : sessions) {
            if (host.equals(session.host())) {
                return session;
            }
        }
        throw new AssertionError("no session on " + host);
    }

    private void freeze(String name) throws Exception {
        AtomicBoolean state = (AtomicBoolean) field(ConnectionManager.class, name).get(manager);
        await("scheduled task finishes before fixture cleanup", () -> state.compareAndSet(false, true));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void await(String message, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
        do {
            if (condition.call()) {
                return;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        fail(message);
    }

    private static final class Session implements AutoCloseable {
        private final LBConnection connection;
        private Statement statement;

        private Session(LBConnection connection) {
            this.connection = connection;
        }
        private String host() {
            return connection.getRealConnection().getSqlProxy().toString();
        }
        private void query() throws SQLException {
            try (ResultSet result = statement.executeQuery("select business_value from regression_table")) {
                assertTrue(result.next());
            }
        }
        private void releasePhysical() throws SQLException {
            connection.commit();
            connection.setAutoCommit(true);
            statement.close();
        }
        public void close() throws SQLException {
            connection.close();
        }
    }
}
