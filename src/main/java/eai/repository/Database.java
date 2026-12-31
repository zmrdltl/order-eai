package eai.repository;

import eai.parser.AccessResponseParser;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import oracle.jdbc.pool.OracleDataSource;
import oracle.ucp.UniversalConnectionPoolException;
import oracle.ucp.admin.UniversalConnectionPoolManagerImpl;
import oracle.ucp.jdbc.PoolDataSource;
import oracle.ucp.jdbc.PoolDataSourceFactory;
import org.h2.jdbcx.JdbcDataSource;

public final class Database implements AutoCloseable {
    private final DataSource source;
    private final Connection keepAlive;

    private Database(DataSource source, Connection keepAlive) {
        this.source = source;
        this.keepAlive = keepAlive;
    }

    Database(DataSource source) {
        this(source, null);
    }

    public static Database embedded(Path path, String schema) throws SQLException {
        if (path.toAbsolutePath().toString().contains(";")) {
            throw new IllegalArgumentException();
        }
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:file:" + path.toAbsolutePath()
                + ";MODE=Oracle;TRACE_LEVEL_FILE=0;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0");
        return initialize(ds, schema);
    }

    static Database initialize(JdbcDataSource ds, String schema) throws SQLException {
        String expected = switch (schema) {
            case "orders" -> "ORDER_TB";
            case "shipments" -> "SHIPMENT_TB";
            default -> throw new IllegalArgumentException();
        };
        // H2는 마지막 연결을 닫으면 종료된다. 초기화에 쓴 연결을 DB와 함께 닫는다.
        var c = ds.getConnection();
        try {
            try (var tables = c.getMetaData().getTables(null, "PUBLIC", null, new String[] {"TABLE"})) {
                if (tables.next()) {
                    if (!expected.equals(tables.getString("TABLE_NAME")) || tables.next()) {
                        throw new SQLException("unexpected local schema");
                    }
                    return new Database(ds, c);
                }
            }
            try (var statement = c.createStatement()) {
                if (schema.equals("orders")) {
                    statement.execute("RUNSCRIPT FROM 'classpath:orders.sql'");
                } else {
                    statement.execute("RUNSCRIPT FROM 'classpath:shipments.sql'");
                }
            }
            return new Database(ds, c);
        } catch (SQLException | RuntimeException failure) {
            try (c) {
                throw failure;
            }
        }
    }

    public static Database pooledOracle(AccessResponseParser.Endpoint endpoint, int limit) throws SQLException {
        var pool = PoolDataSourceFactory.getPoolDataSource();
        pool.setConnectionPoolName("eai-" + UUID.randomUUID());
        pool.setConnectionFactoryClassName(OracleDataSource.class.getName());
        pool.setURL(endpoint.jdbcUrl());
        pool.setUser(endpoint.user());
        pool.setPassword(endpoint.password());
        pool.setInitialPoolSize(0);
        pool.setMinPoolSize(0);
        pool.setMaxPoolSize(limit);
        pool.setMaxStatements(16);
        pool.setConnectionWaitDuration(java.time.Duration.ofSeconds(5));
        pool.setConnectionProperty("oracle.net.CONNECT_TIMEOUT", "5000");
        pool.setConnectionProperty("oracle.jdbc.ReadTimeout", "10000");
        pool.setValidateConnectionOnBorrow(true);
        // 방금 사용한 연결은 1초 동안 대여할 때마다 DB에 확인 요청을 보내지 않는다.
        pool.setSecondsToTrustIdleConnection(1);
        return new Database(pool);
    }

    @Override
    public void close() throws SQLException {
        if (keepAlive != null) {
            keepAlive.close();
        }
        if (source instanceof PoolDataSource pool) {
            try {
                var manager = UniversalConnectionPoolManagerImpl.getUniversalConnectionPoolManager();
                for (String name : manager.getConnectionPoolNames()) {
                    if (name.equals(pool.getConnectionPoolName())) {
                        manager.destroyConnectionPool(name);
                    }
                }
            } catch (UniversalConnectionPoolException e) {
                throw new SQLException("pool shutdown", e);
            }
        }
    }

    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    public static final class ConnectionUnavailable extends java.sql.SQLTransientConnectionException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        ConnectionUnavailable(SQLException cause) {
            super("connection unavailable", cause.getSQLState(), cause.getErrorCode(), cause);
        }
    }

    private Connection borrow() throws SQLException {
        try {
            return source.getConnection();
        } catch (SQLException failure) {
            throw new ConnectionUnavailable(failure);
        }
    }

    // 잠금 없는 단일 SELECT는 결과를 닫을 때 끝낸다. 쓰기와 FOR UPDATE는 transaction을 쓴다.
    <T> T query(Work<T> read) throws SQLException {
        try (var c = borrow()) {
            if (!c.getAutoCommit()) {
                c.setAutoCommit(true);
            }
            return read.run(c);
        }
    }

    public <T> T transaction(Work<T> work) throws SQLException {
        try (var c = borrow()) {
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException problem) {
                try {
                    c.rollback();
                } catch (SQLException failure) {
                    problem.addSuppressed(failure);
                }
                throw problem;
            }
        }
    }

    public static String errorCode(SQLException error) {
        return error.getClass().getSimpleName() + " code=" + error.getErrorCode();
    }

    public static boolean duplicate(SQLException failure) {
        return failure.getErrorCode() == 1 && "23000".equals(failure.getSQLState())
                || "23505".equals(failure.getSQLState());
    }
}
