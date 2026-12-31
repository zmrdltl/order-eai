package eai.parser;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AccessResponseParserTest {
    private static final String INPUT = "synthetic-unlock";
    private static final String HOST = "127.0.0.1";

    private static String encrypted(String value) throws Exception {
        var digest = MessageDigest.getInstance("SHA-1").digest(INPUT.getBytes(UTF_8));
        var cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Arrays.copyOf(digest, 16), "AES"));
        return Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(UTF_8)));
    }

    private static Map<String, String> server(String port, String table) throws Exception {
        return Map.of(
                "URL",
                encrypted("jdbc:oracle:thin:@" + HOST + ":" + port + ":local"),
                "ID",
                encrypted("example"),
                "PASSWORD",
                encrypted("dummy"),
                "TABLE",
                encrypted(table));
    }

    private static byte[] response(String secondPort, String xml) throws Exception {
        var ftp = Map.of(
                "URL",
                encrypted(HOST),
                "PORT",
                encrypted("2121"),
                "ID",
                encrypted("example"),
                "PASSWORD",
                encrypted("dummy"),
                "PATH",
                encrypted("reports/out/"));
        return new Gson()
                .toJson(Map.of(
                        "APPLICANT_KEY",
                        "synthetic-key",
                        "ORDER_TB_CONN",
                        server("1521", "ORDER_TB"),
                        "SHIPMENT_TB_CONN",
                        server(secondPort, "SHIPMENT_TB"),
                        "FTP_CONN",
                        ftp,
                        "SAMPLE_DATA",
                        Base64.getEncoder().encodeToString(xml.getBytes(Charset.forName("EUC-KR")))))
                .getBytes(UTF_8);
    }

    @ParameterizedTest
    @CsvSource({"synthetic-unlock, 2121, 0, 주문 XML을 확인했습니다", "invalid, 2121, 1, 복호화", "synthetic-unlock, 2122, 1, 접속 대상"
    })
    void launcherChecksTheIssuedResponseInJava(
            String phone, int ftpPort, int expected, String message, @TempDir Path root) throws Exception {
        var local = Files.createDirectory(root.resolve("local"));
        Files.write(
                local.resolve("access-response.json"),
                response("1522", Files.readString(Path.of("scripts/orders.xml"))));
        var config = Files.createFile(
                root.resolve(".env.local"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(
                config,
                java.util.List.of(
                        "ORDER_EAI_MODE=issued",
                        "ORDER_EAI_ORDERS_TARGET=127.0.0.1:1521:local",
                        "ORDER_EAI_SHIPPING_TARGET=127.0.0.1:1522:local",
                        "ORDER_EAI_FTP_TARGET=127.0.0.1:" + ftpPort,
                        "ORDER_EAI_APPLICANT_PHONE=" + phone));
        Files.copy(Path.of("start"), root.resolve("start"));
        // Gradle이 방금 만든 배포본을 사용한다. 테스트 안에서 Gradle을 다시 실행하지 않는다.
        Files.createSymbolicLink(root.resolve("build"), Path.of("build").toAbsolutePath());
        var wrapper = Files.writeString(root.resolve("gradlew"), """
                #!/bin/sh
                test "$*" = "-q installDist" && test -x build/install/order-eai/bin/order-eai
                """);
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
        var command = new ProcessBuilder("python3", "-B", "-S", "start", "check")
                .directory(root.toFile())
                .redirectErrorStream(true);
        command.environment().keySet().removeIf(key -> key.startsWith("ORDER_EAI_"));
        command.environment().put("HOME", root.toString());
        command.environment().put("JAVA_HOME", System.getProperty("java.home"));
        var process = command.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            String output = new String(process.getInputStream().readAllBytes(), UTF_8);
            assertEquals(expected, process.exitValue());
            assertTrue(output.contains(message));
            for (String hidden : new String[] {phone, HOST, "synthetic-key", "dummy", "buyer1", "<HEADER>"}) {
                assertFalse(output.contains(hidden));
            }
            assertFalse(Files.exists(local.resolve("run")));
            assertFalse(Files.exists(root.resolve("Postman/files/order-eai-issued.xml")));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void readsOneResponseFromPipeAndRejectsInvalidLengths() throws Exception {
        var pipe = new java.io.ByteArrayOutputStream();
        byte[] phone = INPUT.getBytes(UTF_8);
        pipe.write(phone.length);
        pipe.write(phone);
        pipe.write(response("1522", Files.readString(Path.of("scripts/orders.xml"))));
        var settings = AccessResponseParser.read(new ByteArrayInputStream(pipe.toByteArray()));
        assertEquals("synthetic-key", settings.applicantKey());
        assertThrows(IllegalArgumentException.class, () -> AccessResponseParser.read(InputStream.nullInputStream()));
        for (byte[] invalid : new byte[][] {{0}, {(byte) 129}, {2, 1}}) {
            assertThrows(
                    IllegalArgumentException.class, () -> AccessResponseParser.read(new ByteArrayInputStream(invalid)));
        }
    }

    @Test
    void offlineImportDoesNotExposeCredentials() throws Exception {
        byte[] bytes = response("1522", Files.readString(Path.of("scripts/orders.xml")));
        var config = AccessResponseParser.decode(bytes, INPUT.getBytes(UTF_8));
        assertEquals("synthetic-key", config.applicantKey());
        assertEquals(1521, config.orders().port());
        assertEquals(1522, config.shipments().port());
        assertEquals("example", config.ftp().user());
        assertEquals("dummy", config.orders().password());
        assertFalse(config.toString().contains("synthetic-key"));
        assertFalse(config.ftp().toString().contains("dummy"));
        config.orders().checkDestination("127.0.0.1:1521:local");
        config.ftp().checkDestination("127.0.0.1:2121");
        assertThrows(IllegalArgumentException.class, () -> config.orders().checkDestination("127.0.0.1:1521/other"));
        assertThrows(IllegalArgumentException.class, () -> config.orders().checkDestination("127.0.0.1:1522"));
        assertThrows(
                javax.crypto.BadPaddingException.class,
                () -> AccessResponseParser.decode(bytes, "invalid".getBytes(UTF_8)));
    }

    @Test
    void acceptsSampleWithoutTrailingPadding() throws Exception {
        String xml = Files.readString(Path.of("scripts/orders.xml")) + " ";
        var response = com.google.gson.JsonParser.parseString(new String(response("1522", xml), UTF_8))
                .getAsJsonObject();
        String sample = response.get("SAMPLE_DATA").getAsString();
        assertTrue(sample.endsWith("="));
        response.addProperty("SAMPLE_DATA", sample.replace("=", ""));
        assertNotNull(AccessResponseParser.decode(response.toString().getBytes(UTF_8), INPUT.getBytes(UTF_8)));
    }

    @Test
    void invalidConnectionsAndMalformedSampleFailWithoutNetworkAccess() throws Exception {
        var xml = Files.readString(Path.of("scripts/orders.xml"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AccessResponseParser.decode(response("70000", xml), INPUT.getBytes(UTF_8)));
        assertThrows(
                IllegalArgumentException.class,
                () -> AccessResponseParser.decode(response("1522", "<orders/>"), INPUT.getBytes(UTF_8)));
        assertThrows(
                IllegalArgumentException.class,
                () -> AccessResponseParser.decode(new byte[2 * 1024 * 1024 + 1], INPUT.getBytes(UTF_8)));
    }

    @Test
    void sharedInstanceKeepsDistinctTablesAndFtpDirectory() throws Exception {
        var xml = Files.readString(Path.of("scripts/orders.xml"));
        var bytes = response("1521", xml);
        var settings = AccessResponseParser.decode(bytes, INPUT.getBytes(UTF_8));
        assertEquals("jdbc:oracle:thin:@127.0.0.1:1521:local", settings.orders().jdbcUrl());
        assertEquals(settings.orders().jdbcUrl(), settings.shipments().jdbcUrl());
        assertEquals("reports/out/", settings.ftp().directory());
        var tree =
                com.google.gson.JsonParser.parseString(new String(bytes, UTF_8)).getAsJsonObject();
        var ship = tree.getAsJsonObject("SHIPMENT_TB_CONN");
        ship.addProperty("TABLE", encrypted("ORDER_TB"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AccessResponseParser.decode(tree.toString().getBytes(UTF_8), INPUT.getBytes(UTF_8)));
        ship.addProperty("TABLE", encrypted("SHIPMENT_TB"));
        ship.addProperty("URL", encrypted("jdbc:oracle:thin:@//127.0.0.1:1521/x?option=bad"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AccessResponseParser.decode(tree.toString().getBytes(UTF_8), INPUT.getBytes(UTF_8)));
    }

    @Test
    void environmentDoesNotChangeWhenPortFormattingOrPasswordChanges() {
        var left = new AccessResponseParser.Endpoint(HOST, Integer.parseInt("01521"), "app", "one", "LOCAL");
        var right = new AccessResponseParser.Endpoint(HOST, 1521, "app", "two", "local");
        assertEquals(left.identity(), right.identity());
    }
}
