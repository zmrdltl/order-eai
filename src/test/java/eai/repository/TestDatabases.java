package eai.repository;

import eai.parser.AccessResponseParser;
import java.sql.SQLException;
import java.util.UUID;
import oracle.jdbc.pool.OracleDataSource;
import org.h2.jdbcx.JdbcDataSource;

public final class TestDatabases {
    private TestDatabases() {}

    public static Database memory(String schema) throws SQLException {
        return memory(new JdbcDataSource(), schema);
    }

    public static Database memory(JdbcDataSource ds, String schema) throws SQLException {
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle");
        return Database.initialize(ds, schema);
    }

    public static int scalar(Database db, String sql) throws SQLException {
        return db.transaction(c -> {
            try (var st = c.createStatement();
                    var rs = st.executeQuery(sql)) {
                rs.next();
                return rs.getInt(1);
            }
        });
    }

    // 연결 풀을 사용하지 않는 비교 시험에서만 쓴다.
    public static Database directOracle(int port, String service, String user, String password) throws SQLException {
        return new Database(directSource(port, service, user, password));
    }

    public static OracleDataSource directSource(int port, String service, String user, String password)
            throws SQLException {
        var ds = new OracleDataSource();
        ds.setURL(new AccessResponseParser.Endpoint("127.0.0.1", port, user, password, service).jdbcUrl());
        ds.setUser(user);
        ds.setPassword(password);
        ds.setLoginTimeout(5);
        ds.setConnectionProperty("oracle.jdbc.ReadTimeout", "10000");
        return ds;
    }
}
