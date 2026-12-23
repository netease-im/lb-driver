package com.netease.nim.lbd;

import com.netease.nim.lbd.util.LBDriverUrlParser;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class RealConnectionCreationTest {

    @Test
    public void closedConnectionDoesNotStartCreating() throws Exception {
        TestDriver driver = new TestDriver(0, null);
        RealConnection connection = connection(driver);
        connection.close();
        try {
            connection.syncCreating();
            fail("closed connection must reject creation");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("closed"));
        }
        assertEquals(0, driver.attempts.get());
    }

    @Test
    public void closeWhileCreatorWaitsForMonitorPreventsPhysicalCreation() throws Exception {
        TestDriver driver = new TestDriver(0, null);
        RealConnection connection = connection(driver);
        FutureTask<Boolean> creation = new FutureTask<>(connection::syncCreating);
        synchronized (connection) {
            Thread creator = start(creation);
            awaitBlocked(creator);
            connection.close();
        }
        assertTrue(failure(creation).getMessage().contains("closed"));
        assertTrue(connection.isClosed());
        assertEquals(0, driver.attempts.get());
        assertEquals(0, driver.opened.get());
    }

    @Test
    public void failedCreationIsNotRetriedByAnotherWaitingCreator() throws Exception {
        SQLException connectError = new SQLException("injected connect failure", "08001");
        TestDriver driver = new TestDriver(1, connectError);
        RealConnection connection = connection(driver);
        FutureTask<Boolean> first = new FutureTask<>(connection::syncCreating);
        FutureTask<Boolean> second = new FutureTask<>(connection::syncCreating);
        try {
            start(first);
            assertTrue(driver.entered.await(3, TimeUnit.SECONDS));
            Thread waiter = start(second);
            awaitBlocked(waiter);
        } finally {
            driver.release.countDown();
        }
        assertSame(connectError, failure(first).getCause());
        assertSame(connectError, failure(second));
        assertFalse(connection.isHealthy());
        assertEquals(1, driver.attempts.get());
        assertEquals(0, driver.opened.get());
    }

    @Test
    public void concurrentCreatorsShareOnePhysicalConnection() throws Exception {
        TestDriver driver = new TestDriver(1, null);
        RealConnection connection = connection(driver);
        FutureTask<Boolean> first = new FutureTask<>(connection::syncCreating);
        FutureTask<Boolean> second = new FutureTask<>(connection::syncCreating);
        try {
            start(first);
            assertTrue(driver.entered.await(3, TimeUnit.SECONDS));
            Thread waiter = start(second);
            awaitBlocked(waiter);
        } finally {
            driver.release.countDown();
        }
        assertTrue(first.get(3, TimeUnit.SECONDS));
        assertFalse(second.get(3, TimeUnit.SECONDS));
        assertEquals(1, driver.attempts.get());
        assertEquals(1, driver.opened.get());
        connection.close();
        assertEquals(1, driver.closed.get());
    }

    @Test
    public void differentConnectionsCanCreateInParallel() throws Exception {
        TestDriver driver = new TestDriver(2, null);
        RealConnection firstConnection = connection(driver);
        RealConnection secondConnection = connection(driver);
        FutureTask<Boolean> first = new FutureTask<>(firstConnection::syncCreating);
        FutureTask<Boolean> second = new FutureTask<>(secondConnection::syncCreating);
        try {
            start(first);
            start(second);
            assertTrue("different connections must enter connect concurrently",
                    driver.entered.await(3, TimeUnit.SECONDS));
        } finally {
            driver.release.countDown();
        }
        assertTrue(first.get(3, TimeUnit.SECONDS));
        assertTrue(second.get(3, TimeUnit.SECONDS));
        assertEquals(2, driver.opened.get());
        firstConnection.close();
        secondConnection.close();
        assertEquals(2, driver.closed.get());
    }

    private static RealConnection connection(TestDriver driver) throws SQLException {
        LBDriverUrl url = LBDriverUrlParser.parseUrl("jdbc:mysql:lb:local://127.0.0.1:6000/test",
                new Properties());
        return new RealConnection(new SqlProxy("127.0.0.1", 6000), driver, url);
    }

    private static Thread start(FutureTask<Boolean> task) {
        Thread thread = new Thread(task, "real-connection-creator-test");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals("creator must have passed the outer state checks", Thread.State.BLOCKED, thread.getState());
    }

    private static Throwable failure(FutureTask<Boolean> task) throws Exception {
        try {
            task.get(3, TimeUnit.SECONDS);
            fail("creation must fail");
            return null;
        } catch (ExecutionException expected) {
            return expected.getCause();
        }
    }

    private static final class TestDriver implements Driver {
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger opened = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final SQLException firstFailure;

        private TestDriver(int concurrentCreators, SQLException firstFailure) {
            entered = new CountDownLatch(concurrentCreators);
            release = new CountDownLatch(concurrentCreators == 0 ? 0 : 1);
            this.firstFailure = firstFailure;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            int attempt = attempts.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) {
                    throw new SQLException("test connect barrier timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("test connect interrupted", e);
            }
            if (attempt == 1 && firstFailure != null) {
                throw firstFailure;
            }
            opened.incrementAndGet();
            AtomicBoolean connectionClosed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("close".equals(method.getName())) {
                            if (connectionClosed.compareAndSet(false, true)) {
                                closed.incrementAndGet();
                            }
                            return null;
                        }
                        if ("isClosed".equals(method.getName())) {
                            return connectionClosed.get();
                        }
                        return null;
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
}
