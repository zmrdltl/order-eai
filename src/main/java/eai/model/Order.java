package eai.model;

import java.util.regex.Pattern;

public record Order(
        String orderId, String userId, String itemId, String name, String address, String itemName, String price) {
    public enum Outcome {
        CREATED,
        REPLAY,
        CONFLICT,
        FIELD_TOO_LONG,
        ORDER_ACCEPT_ERROR,
        ORDER_REPLAY_LOOKUP
    }

    public static final int ID_CAPACITY = 26 * 1000;
    public static final Pattern ID = Pattern.compile("[A-Z][0-9]{3}");
    public static final Pattern CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,99}");
    public static final Pattern PRICE = Pattern.compile("(?=0*[1-9])[0-9]{1,100}");

    public static void checkText(String value) {
        if (value.isBlank() || value.length() > 100 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException();
        }
    }

    @Override
    public String toString() {
        return "Order[redacted]";
    }
}
