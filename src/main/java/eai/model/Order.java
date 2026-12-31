package eai.model;

import java.util.regex.Pattern;

public record Order(
        String orderId, String userId, String itemId, String name, String address, String itemName, String price) {
    public enum Outcome {
        CREATED,
        REPLAY,
        CONFLICT,
        FIELD_TOO_LONG,
        ROLLED_BACK,
        ORDER_ACCEPT_ERROR,
        ORDER_REPLAY_LOOKUP
    }

    public static final int ID_CAPACITY = 26 * 1000;
    public static final Pattern ID = Pattern.compile("[A-Z][0-9]{3}");

    private static final Pattern SIGNED_NUMBER = Pattern.compile("[+-][0-9]+(?:\\.[0-9]+)?");

    public static void checkReportField(String value) {
        checkText(value);
        String text = value.strip();
        if ("=+-@".indexOf(text.charAt(0)) >= 0 && !SIGNED_NUMBER.matcher(text).matches()) {
            throw new IllegalArgumentException();
        }
    }

    public static void checkText(String value) {
        if (value == null
                || value.isBlank()
                || value.codePointCount(0, value.length()) > 100
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException();
        }
    }

    @Override
    public String toString() {
        return "Order[redacted]";
    }
}
