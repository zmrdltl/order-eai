package eai.parser;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import eai.model.Order;
import eai.model.Receipt;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.parsers.ParserConfigurationException;

/** 발급 응답은 메모리에서만 읽는다. 이 클래스는 네트워크를 사용하지 않는다. */
public final class AccessResponseParser {
    private AccessResponseParser() {}

    private static final int LIMIT = 2 * 1024 * 1024;
    private static final int PHONE_LIMIT = 128;
    private static final Gson JSON =
            new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private static final Pattern ORACLE =
            Pattern.compile("jdbc:oracle:thin:@(?://)?([A-Za-z0-9.-]+):([0-9]{1,5})([:/])([A-Za-z0-9_.-]{1,100})");

    public record Endpoint(
            String host, int port, String user, String password, String service, boolean sid, String directory) {
        public Endpoint(String host, int port, String user, String password, String service) {
            this(host, port, user, password, service, false, "");
        }

        public Endpoint {
            if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")
                    || port < 1
                    || port > 65535
                    || user.isBlank()
                    || password.isBlank()
                    || !service.matches("[A-Za-z0-9_.-]{0,100}")
                    || !directory.matches("[A-Za-z0-9_./-]{0,255}")
                    || directory.contains("..")
                    || user.chars().anyMatch(Character::isISOControl)
                    || password.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException();
            }
        }

        public String identity() {
            return Receipt.of(
                    "endpoint",
                    host.toLowerCase(java.util.Locale.ROOT) + ":" + port,
                    (sid ? ":" : "") + service.toUpperCase(java.util.Locale.ROOT) + "\0" + user
                            + (directory.isEmpty() ? "" : "\0" + directory));
        }

        public String jdbcUrl() {
            if (service.isEmpty()) {
                throw new IllegalArgumentException();
            }
            return "jdbc:oracle:thin:@" + (sid ? "" : "//") + host + ":" + port + (sid ? ":" : "/") + service;
        }

        public void checkDestination(String expected) {
            String target = host + ":" + port + (service.isEmpty() ? "" : (sid ? ":" : "/") + service);
            if (!target.equalsIgnoreCase(expected)) {
                throw new IllegalArgumentException();
            }
        }

        @Override
        public String toString() {
            return "Endpoint[redacted]";
        }
    }

    public record Settings(String applicantKey, Endpoint orders, Endpoint shipments, Endpoint ftp) {
        public Settings {
            Order.checkText(applicantKey);
            if ((orders == null) != (shipments == null)) {
                throw new IllegalArgumentException();
            }
        }

        @Override
        public String toString() {
            return "Settings[redacted]";
        }
    }

    public static Settings read(InputStream input)
            throws IOException, GeneralSecurityException, ParserConfigurationException {
        // 실행 스크립트가 길이 한 바이트, 전화번호, 발급 응답 원본을 순서대로 보낸다.
        int length = input.read();
        if (length < 1 || length > PHONE_LIMIT) {
            throw new IllegalArgumentException();
        }
        byte[] phone = input.readNBytes(length);
        try {
            if (phone.length != length) {
                throw new IllegalArgumentException();
            }
            byte[] response = input.readNBytes(LIMIT + 1);
            try {
                return decode(response, phone);
            } finally {
                Arrays.fill(response, (byte) 0);
            }
        } finally {
            Arrays.fill(phone, (byte) 0);
        }
    }

    static Settings decode(byte[] response, byte[] phone)
            throws CharacterCodingException, GeneralSecurityException, ParserConfigurationException {
        if (response.length > LIMIT || phone.length == 0 || phone.length > PHONE_LIMIT) {
            throw new IllegalArgumentException();
        }
        Map<String, Object> fields = JSON.fromJson(utf8(response), new TypeToken<Map<String, Object>>() {});
        if (fields == null) {
            throw new IllegalArgumentException();
        }
        checkSample(string(fields, "SAMPLE_DATA"));
        Cipher cipher = decryptionCipher(phone);
        return new Settings(
                string(fields, "APPLICANT_KEY"),
                endpoint(fields, "ORDER_TB_CONN", cipher),
                endpoint(fields, "SHIPMENT_TB_CONN", cipher),
                endpoint(fields, "FTP_CONN", cipher));
    }

    private static void checkSample(String data) throws ParserConfigurationException {
        byte[] sample = Base64.getDecoder().decode(data);
        try {
            if (new OrderXmlParser().parse(sample, "EUC-KR").lines().isEmpty()) {
                throw new IllegalArgumentException();
            }
        } finally {
            Arrays.fill(sample, (byte) 0);
        }
    }

    // 발급 규격에 맞춰 접속 정보를 복호화할 때만 사용한다.
    private static Cipher decryptionCipher(byte[] phone) throws GeneralSecurityException {
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(phone);
        try {
            var cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hash, 0, 16, "AES"));
            return cipher;
        } finally {
            Arrays.fill(hash, (byte) 0);
        }
    }

    private static Endpoint endpoint(Map<String, Object> fields, String group, Cipher cipher)
            throws CharacterCodingException, GeneralSecurityException {
        if (!(fields.get(group) instanceof Map<?, ?> connection)) {
            throw new IllegalArgumentException();
        }
        String url = decrypt(connection, "URL", cipher);
        String user = decrypt(connection, "ID", cipher);
        String password = decrypt(connection, "PASSWORD", cipher);
        if (group.equals("FTP_CONN")) {
            return new Endpoint(
                    url,
                    Integer.parseInt(decrypt(connection, "PORT", cipher)),
                    user,
                    password,
                    "",
                    false,
                    decrypt(connection, "PATH", cipher));
        }
        String table = group.equals("ORDER_TB_CONN") ? "ORDER_TB" : "SHIPMENT_TB";
        var match = ORACLE.matcher(url);
        if (!table.equals(decrypt(connection, "TABLE", cipher))
                || !match.matches()
                || url.contains("@//") && match.group(3).equals(":")) {
            throw new IllegalArgumentException();
        }
        return new Endpoint(
                match.group(1),
                Integer.parseInt(match.group(2)),
                user,
                password,
                match.group(4),
                match.group(3).equals(":"),
                "");
    }

    private static String decrypt(Map<?, ?> fields, String field, Cipher cipher)
            throws CharacterCodingException, GeneralSecurityException {
        byte[] plain = cipher.doFinal(Base64.getDecoder().decode(string(fields, field)));
        try {
            return utf8(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static String utf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static String string(Map<?, ?> fields, String key) {
        if (fields.get(key) instanceof String value && !value.isBlank()) {
            return value;
        }
        throw new IllegalArgumentException();
    }
}
