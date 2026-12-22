package com.netease.nim.lbd;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.*;
import java.util.concurrent.Executor;

/**
 * logic connection
 * <p>
 * Created by caojiajun on 2025/12/3
 */
public class LBConnection implements Connection {

    private static final Logger logger = LoggerFactory.getLogger(LBConnection.class);
    private final ConnectionManager connectionManager;
    private final List<LBStatement> stmts = new ArrayList<>();

    private volatile RealConnection realConnection;
    private volatile SQLException fatalException = null;
    private volatile boolean isBroken = false;
    private boolean isAutoCommit = true;
    private boolean isTransactionBegun = false;
    private volatile boolean isClosed = false;
    private final LBDriverUrl lbDriverUrl;
    private String schemaName;

    /**
     * LBConnection
     * @param connectionManager connectionManager
     * @param lbDriverUrl lbDriverUrl
     * @throws SQLException exception
     */
    public LBConnection(ConnectionManager connectionManager, LBDriverUrl lbDriverUrl) throws SQLException {
        this.connectionManager = connectionManager;
        this.lbDriverUrl = lbDriverUrl;
        this.schemaName = lbDriverUrl.getSchemaName();
        connectionManager.registerLogicalConnection();
    }

    /**
     * realConnection
     * @return realConnection
     */
    public RealConnection getRealConnection() {
        return realConnection;
    }

    /**
     * isTransactionBegun
     * @return isTransactionBegun
     */
    protected boolean isTransactionBegun() {
        return isTransactionBegun;
    }

    /**
     * isTransactionBegun
     * @param isTransactionBegun isTransactionBegun
     */
    protected void setTransactionBegun(boolean isTransactionBegun) {
        this.isTransactionBegun = isTransactionBegun;
    }

    /**
     * isInTransaction
     * @return isInTransaction
     */
    protected boolean isInTransaction() {
        return !isAutoCommit || isTransactionBegun;
    }

    /**
     * checkRecyclingConnection
     */
    protected void checkRecyclingConnection() {
        if (realConnection != null && stmts.isEmpty() && !isInTransaction() && !realConnection.isClosed()) {
            connectionManager.returnConnection(realConnection);
            realConnection = null;
        }
    }

    /**
     * errorWrapper
     * @param error error
     * @return wrappered exception
     * @throws SQLException exception
     */
    protected SQLException errorWrapper(Throwable error) throws SQLException {
        if (error instanceof SQLException) {
            SQLException sqlEx = (SQLException) error;
            if (realConnection != null) {
                if (lbDriverUrl.getExceptionSorter().isExceptionFatal(sqlEx)) {
                    isBroken = true;
                    fatalException = sqlEx;
                    if (realConnection != null) {
                        realConnection.markUnhealthy();
                    }
                    if (isTransactionBegun()) {
                        setTransactionBegun(false);
                    }
                    try {
                        closeStatements();
                    } catch (SQLException | RuntimeException e) {
                        if (e != sqlEx) {
                            sqlEx.addSuppressed(e);
                        }
                        logger.error("close statements error", e);
                    } finally {
                        //连接池看到 isClosed() 为 true 后可能跳过 close()，致命异常必须主动注销逻辑连接。
                        try {
                            unregisterLogicalConnection();
                        } catch (RuntimeException e) {
                            sqlEx.addSuppressed(e);
                            logger.error("close broken connection error", e);
                        }
                    }
                }
            }
            return sqlEx;
        }
        return new SQLException("SQLException thrown by ", error);
    }

    /**
     * check is closed
     * @throws SQLException exception
     */
    public void checkClosed() throws SQLException {
        if (isClosed) {
            throw new SQLException("No operations allowed after connection closed.", "08003", 0);
        }
    }

    /**
     * check is closed/broken
     * @throws SQLException exception
     */
    protected void checkStatus() throws SQLException {
        checkClosed();
        if (isBroken) {
            if (fatalException != null) {
                if (fatalException.getMessage() != null) {
                    throw new SQLException("No operations allowed after connection broken by fatal error. error = " + fatalException.getMessage(), fatalException.getSQLState());
                } else {
                    throw new SQLException("No operations allowed after connection broken by fatal error.", fatalException.getSQLState());
                }
            }
            throw new SQLException("No operations allowed after connection broken by fatal error.", "08003", 0);
        }
    }

    private void initCurrentConnection() throws SQLException {
        if (realConnection != null) {
            return;
        }

        realConnection = connectionManager.getConnection();
        if (realConnection == null) {
            throw new SQLException("getConnection null");
        }

        setInternalAutoCommit();
    }

    private void setInternalAutoCommit() throws SQLException {
        Connection conn = realConnection.getPhysicalConnection();
        if (conn.getAutoCommit() != isAutoCommit) {
            try {
                conn.setAutoCommit(isAutoCommit);
            } catch (SQLException e) {
                throw errorWrapper(e);
            }
        }
    }

    @Override
    public void setAutoCommit(boolean autoCommit) throws SQLException {
        checkStatus();
        isAutoCommit = autoCommit;
        if (realConnection != null) {
            setInternalAutoCommit();
        }
        if (autoCommit) {
            checkRecyclingConnection();
        }
    }

    private Connection getPhysicalConnection() {
        return realConnection.getPhysicalConnection();
    }

    protected void unregisterStatement(Statement stmt) {
        for (Iterator<LBStatement> it = stmts.iterator(); it.hasNext();) {
            if (stmt == it.next()) {
                it.remove();
                checkRecyclingConnection();
                return;
            }
        }
    }

    @Override
    public Statement createStatement() throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBStatement lbStatement = null;
        try {
            lbStatement = new LBStatement(getPhysicalConnection().createStatement(), this);
            stmts.add(lbStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbStatement;
    }

    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBStatement lbStatement = null;
        try {
            lbStatement = new LBStatement(getPhysicalConnection().createStatement(resultSetType,
                    resultSetConcurrency), this);
            stmts.add(lbStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbStatement;
    }

    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability)
            throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBStatement lbStatement = null;
        try {
            lbStatement = new LBStatement(getPhysicalConnection().createStatement(resultSetType,
                    resultSetConcurrency, resultSetHoldability), this);
            stmts.add(lbStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(getPhysicalConnection().prepareStatement(sql), this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(
                    getPhysicalConnection().prepareStatement(sql, autoGeneratedKeys), this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(getPhysicalConnection().prepareStatement(sql, columnIndexes),
                    this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(getPhysicalConnection().prepareStatement(sql, columnNames),
                    this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(getPhysicalConnection().
                    prepareStatement(sql, resultSetType, resultSetConcurrency), this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                              int resultSetHoldability) throws SQLException {
        checkStatus();

        initCurrentConnection();

        LBPreparedStatement lbPreparedStatement = null;
        try {
            lbPreparedStatement = new LBPreparedStatement(getPhysicalConnection().
                    prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability), this, sql);
            stmts.add(lbPreparedStatement);
        } catch (SQLException ex) {
            throw errorWrapper(ex);
        }

        return lbPreparedStatement;
    }

    @Override
    public boolean getAutoCommit() throws SQLException {
        return isAutoCommit;
    }

    @Override
    public void commit() throws SQLException {
        checkStatus();

        if (realConnection != null) {
            try {
                getPhysicalConnection().commit();
            } catch (SQLException ex) {
                throw errorWrapper(ex);
            }
        }
        if (isTransactionBegun()) {
            setTransactionBegun(false);
        }
        checkRecyclingConnection();
    }

    @Override
    public void rollback() throws SQLException {
        checkClosed();

        if (realConnection != null) {
            try {
                getPhysicalConnection().rollback();
            } catch (SQLException ex) {
                throw errorWrapper(ex);
            }
        }
        if (isTransactionBegun()) {
            setTransactionBegun(false);
        }
        checkRecyclingConnection();
    }

    @Override
    public void rollback(Savepoint savepoint) throws SQLException {
        unsupported();
    }

    private void closeStatements() throws SQLException {
        if (!stmts.isEmpty()) {
            List<LBStatement> stmtList = new ArrayList<>(stmts);
            for (LBStatement stmt : stmtList) {
                stmt.close();
            }
            stmts.clear();
        }
    }

    private synchronized void unregisterLogicalConnection() {
        if (isClosed) {
            return;
        }
        try {
            connectionManager.unregisterLogicalConnection(this);
        } finally {
            //注销时即使物理关闭失败，计数也已经扣除；后续 close() 不得再次注销。
            realConnection = null;
            isClosed = true;
        }
    }

    @Override
    public void close() throws SQLException {
        if (isClosed) {
            return;
        }
        SQLException sqlEx = null;
        try {
            try {
                closeStatements();
            } catch (SQLException e) {
                sqlEx = e;
            }
            if (!isAutoCommit) {
                try {
                    rollback();
                } catch (SQLException e) {
                    sqlEx = e;
                }
            } else if (isTransactionBegun && realConnection != null) {
                realConnection.markUnhealthy();
            }
        } finally {
            if (sqlEx != null && realConnection != null) {
                realConnection.markUnhealthy();
            }
            setTransactionBegun(false);
            unregisterLogicalConnection();
        }
        if (sqlEx != null) {
            throw sqlEx;
        }
    }

    @Override
    public boolean isClosed() throws SQLException {
        //致命异常路径主动完成逻辑注销，避免调用方看到已关闭后跳过必要的清理。
        return isClosed || isBroken;
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        unsupported();
    }

    @Override
    public void abort(Executor executor) throws SQLException {
        unsupported();
    }

    @Override
    public void clearWarnings() throws SQLException {

    }

    @Override
    public Array createArrayOf(String typeName, Object[] elements) throws SQLException {
        return null;
    }

    @Override
    public Blob createBlob() throws SQLException {
        return null;
    }

    @Override
    public Clob createClob() throws SQLException {
        return null;
    }

    @Override
    public NClob createNClob() throws SQLException {
        return null;
    }

    @Override
    public SQLXML createSQLXML() throws SQLException {
        return null;
    }

    @Override
    public Struct createStruct(String typeName, Object[] attributes) throws SQLException {
        return null;
    }

    @Override
    public String getCatalog() throws SQLException {
        return null;
    }

    @Override
    public Properties getClientInfo() throws SQLException {
        return null;
    }

    @Override
    public String getClientInfo(String name) throws SQLException {
        return null;
    }

    @Override
    public int getHoldability() throws SQLException {
        return 0;
    }

    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        return new LBDatabaseMetaData(lbDriverUrl);
    }

    @Override
    public int getNetworkTimeout() throws SQLException {
        unsupported();
        return 0;
    }

    @Override
    public String getSchema() throws SQLException {
        return schemaName;
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        return Connection.TRANSACTION_NONE;
    }

    @Override
    public Map<String, Class<?>> getTypeMap() throws SQLException {
        return null;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        return null;
    }

    @Override
    public boolean isReadOnly() throws SQLException {
        return false;
    }

    @Override
    public boolean isValid(int timeout) throws SQLException {
        if (isClosed()) {
            return false;
        }
        if (realConnection == null) {
            return true;
        }
        if (realConnection.isClosed() || !realConnection.isHealthy()) {
            return false;
        }
        try {
            return realConnection.getPhysicalConnection().isValid(timeout);
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public String nativeSQL(String sql) throws SQLException {
        return null;
    }

    @Override
    public CallableStatement prepareCall(String sql) throws SQLException {
        return null;
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        return null;
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency,
                                         int resultSetHoldability) throws SQLException {
        return null;
    }

    @Override
    public void releaseSavepoint(Savepoint savepoint) throws SQLException {

    }

    @Override
    public void setCatalog(String catalog) throws SQLException {

    }

    @Override
    public void setClientInfo(String name, String value) throws SQLClientInfoException {

    }

    @Override
    public void setClientInfo(Properties properties) throws SQLClientInfoException {

    }

    @Override
    public void setHoldability(int holdability) throws SQLException {

    }

    @Override
    public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {

    }

    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {

    }

    @Override
    public Savepoint setSavepoint() throws SQLException {
        unsupported();
        return null;
    }

    @Override
    public Savepoint setSavepoint(String name) throws SQLException {
        unsupported();
        return null;
    }

    @Override
    public void setSchema(String schema) throws SQLException {
        if (realConnection != null)
            throw new SQLException("Can not set schema while physical connection is binding");
        this.schemaName = schema;
    }

    @Override
    public void setTypeMap(Map<String, Class<?>> map) throws SQLException {

    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return false;
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        unsupported();
        return null;
    }

    private void unsupported() throws SQLException {
        if (lbDriverUrl.getUnsupportedMethodBehavior() == UnsupportedMethodBehavior.ThrowException) {
            throw new SQLException("Not supported method!");
        }
    }
}
