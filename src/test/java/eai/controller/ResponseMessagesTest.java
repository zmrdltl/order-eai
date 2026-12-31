package eai.controller;

import static org.junit.jupiter.api.Assertions.*;

import eai.dto.OrderResult;
import eai.model.Order;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResponseMessagesTest {
    private static String lengthError(Order.Outcome second) {
        var rows = List.of(
                new OrderResult.Row(1, null, "first", Order.Outcome.ROLLED_BACK),
                new OrderResult.Row(2, null, "second", second));
        var result = new OrderResult(rows, 2, 0, 0, 0, List.of(), "FIELD_TOO_LONG");
        return ResponseMessages.describe("INCOMPLETE", 422, result, false);
    }

    @Test
    void identifiesTheItemOnlyWhenTheDatabaseReportedIt() {
        String known = lengthError(Order.Outcome.FIELD_TOO_LONG);
        assertTrue(known.contains("2번째 상품"));
        assertFalse(known.contains("1번째 상품"));
        String unknown = lengthError(Order.Outcome.ROLLED_BACK);
        assertTrue(unknown.contains("순번을 확인할 수 없습니다"));
        assertFalse(unknown.contains("번째 상품"));
    }
}
