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

    public static final class InvalidField extends IllegalArgumentException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        private InvalidField(String reason) {
            super(reason);
        }
    }

    public static void checkText(String value) {
        if (value == null || value.isBlank()) {
            throw new InvalidField("값이 비어 있습니다.");
        }
        if (value.codePointCount(0, value.length()) > 100) {
            throw new InvalidField("값이 100자를 초과했습니다.");
        }
        if (value.chars().anyMatch(Character::isISOControl)) {
            throw new InvalidField("값에 제어 문자가 있습니다.");
        }
    }

    @Override
    public String toString() {
        return "Order[redacted]";
    }
}
