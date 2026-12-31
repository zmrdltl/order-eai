package eai.repository;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SchemaTest {
    @Test
    void orders(@TempDir Path root) throws Exception {
        verify(
                root,
                "orders",
                "ORDER_TB",
                List.of(
                        "ORDER_ID",
                        "APPLICANT_KEY",
                        "USER_ID",
                        "ITEM_ID",
                        "NAME",
                        "ADDRESS",
                        "ITEM_NAME",
                        "PRICE",
                        "STATUS"),
                "CREATE_TIME");
    }

    @Test
    void shipments(@TempDir Path root) throws Exception {
        verify(
                root,
                "shipments",
                "SHIPMENT_TB",
                List.of("SHIPMENT_ID", "APPLICANT_KEY", "ORDER_ID", "ITEM_ID", "ADDRESS"),
                "CREATE_DATE");
    }

    private void verify(Path root, String schema, String table, List<String> columns, String created) throws Exception {
        List<String> key = columns.subList(0, 2);
        String expected = "CREATE TABLE " + table + " ("
                + columns.stream().map(name -> name + " VARCHAR2(100)").collect(Collectors.joining(", "))
                + ", " + created + " TIMESTAMP(6) DEFAULT SYSDATE, PRIMARY KEY (" + String.join(", ", key) + "));";
        String sql = Files.readString(Path.of("src/main/resources", schema + ".sql"));
        assertEquals(
                expected, sql.strip().replaceAll("\\s+", " ").replace("( ", "(").replace(" )", ")"));

        for (Database db : List.of(TestDatabases.memory(schema), Database.embedded(root.resolve(schema), schema))) {
            try (db) {
                db.transaction(c -> {
                    var meta = c.getMetaData();
                    try (var tables = meta.getTables(null, "PUBLIC", null, new String[] {"TABLE"})) {
                        assertTrue(tables.next());
                        assertEquals(table, tables.getString("TABLE_NAME"));
                        assertFalse(tables.next());
                    }
                    var names = new ArrayList<String>();
                    try (var rs = meta.getColumns(null, "PUBLIC", table, null)) {
                        while (rs.next()) {
                            String name = rs.getString("COLUMN_NAME");
                            names.add(name);
                            assertEquals(key.contains(name) ? "NO" : "YES", rs.getString("IS_NULLABLE"));
                            if (name.equals(created)) {
                                assertEquals(Types.TIMESTAMP, rs.getInt("DATA_TYPE"));
                                assertEquals("SYSDATE", rs.getString("COLUMN_DEF"));
                            } else {
                                assertEquals(Types.VARCHAR, rs.getInt("DATA_TYPE"));
                                assertEquals(100, rs.getInt("COLUMN_SIZE"));
                                assertNull(rs.getString("COLUMN_DEF"));
                            }
                        }
                    }
                    var expectedNames = new ArrayList<>(columns);
                    expectedNames.add(created);
                    assertEquals(expectedNames, names);
                    var keys = new TreeMap<Integer, String>();
                    try (var rs = meta.getPrimaryKeys(null, "PUBLIC", table)) {
                        while (rs.next()) {
                            keys.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
                        }
                    }
                    assertEquals(key, List.copyOf(keys.values()));
                    return null;
                });
            }
        }
    }

    @Test
    void neverAddTablesToAnUnexpectedDatabase(@TempDir Path root) throws Exception {
        Path path = root.resolve("one");
        Database.embedded(path, "orders").close();
        assertThrows(SQLException.class, () -> Database.embedded(path, "shipments"));
        Database.embedded(path, "orders").close();
    }

    @Test
    void memoryDatabaseLivesOnlyUntilItsOwnerCloses() throws Exception {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        try (var db = TestDatabases.memory(ds, "orders")) {
            assertEquals(0, TestDatabases.scalar(db, "SELECT COUNT(*) FROM ORDER_TB"));
        }
        // 마지막 연결이 닫혔다면 같은 URL에 다시 연결해도 기존 테이블이 없다.
        try (var c = ds.getConnection();
                var tables = c.getMetaData().getTables(null, "PUBLIC", "ORDER_TB", null)) {
            assertFalse(tables.next());
        }
    }
}
