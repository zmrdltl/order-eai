package eai;

import static org.junit.jupiter.api.Assertions.*;

import eai.parser.AccessResponseParser;
import eai.repository.Database;
import eai.repository.TestDatabases;
import eai.service.export.Upload;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ConfigurationTest {
    @Test
    void installedAppAndBuildRequireTheSamePatchedJdk() throws Exception {
        String settings = java.nio.file.Files.readString(Path.of("settings.gradle"));
        assertTrue(settings.contains("Runtime.Version.parse('" + Main.MINIMUM_JDK + "')"));
        for (var version : java.util.List.of("17.0.20.1", "17.0.21", "17.0.21.1-ea", "17.0.22-ea", "21")) {
            assertFalse(Main.supported(Runtime.Version.parse(version)), version);
        }
        assertTrue(Main.supported(Runtime.Version.parse("17.0.21.1+2-LTS")));
        assertTrue(Main.supported(Runtime.Version.parse("17.0.22")));
    }

    @Test
    void oracleUrlIsLoopbackOnlyWithoutConnecting() throws Exception {
        var ds = TestDatabases.directSource(1521, "orders", "local", "dummy");
        assertEquals("jdbc:oracle:thin:@//127.0.0.1:1521/orders", ds.getURL());
        assertNotNull(java.sql.DriverManager.getDriver(ds.getURL()));
        assertThrows(IllegalArgumentException.class, () -> TestDatabases.directOracle(1521, "bad?settings", "", ""));
        assertThrows(IllegalArgumentException.class, () -> TestDatabases.directOracle(0, "orders", "", ""));
    }

    @Test
    void rejectFtpControlCharactersAndEmbeddedOptions() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new AccessResponseParser.Endpoint("127.0.0.1", 21, "bad\r\n", "dummy", ""));
        assertThrows(IllegalArgumentException.class, () -> Database.embedded(Path.of("bad;opts"), "orders"));
        assertThrows(IllegalArgumentException.class, () -> TestDatabases.memory("other"));
    }

    @Test
    void localConfigurationCannotMixOracleAndEmbeddedDatabases() {
        var endpoint = new AccessResponseParser.Endpoint("127.0.0.1", 1521, "test", "example", "orders");
        assertThrows(
                IllegalArgumentException.class, () -> new AccessResponseParser.Settings("test", endpoint, null, null));
        assertThrows(
                IllegalArgumentException.class, () -> new AccessResponseParser.Settings("test", null, endpoint, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> Upload.ftp(endpoint, "테스트", java.time.Duration.ofSeconds(1), ignored -> {}));
    }
}
