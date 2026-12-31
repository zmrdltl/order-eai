package eai.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class Receipt {
    private static final Pattern REQUEST_KEY = Pattern.compile("[A-Za-z0-9._:~-]{1,255}");

    private Receipt() {}

    public static boolean validKey(String key) {
        return key != null && REQUEST_KEY.matcher(key).matches();
    }

    // 데이터베이스에 접수번호 컬럼을 추가하지 않고 재시작 뒤에도 같은 값을 얻는다.
    public static String of(String kind, String applicantKey, String id) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            String input = kind + "\0" + applicantKey + "\0" + id;
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
