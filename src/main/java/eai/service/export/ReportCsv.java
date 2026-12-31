package eai.service.export;

import eai.model.Order;
import eai.model.Receipt;
import eai.repository.OrderRepository;
import java.io.ByteArrayOutputStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public final class ReportCsv {
    private static final String HEADER = "report_id,order_id,item_id,price\r\n";
    private static final Pattern SIGNED_NUMBER = Pattern.compile("[+-][0-9]+(?:\\.[0-9]+)?");

    private ReportCsv() {}

    public static final class InvalidRow extends SQLException {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    static byte[] create(OrderRepository orders, String receipt, Consumer<String> audit) throws SQLException {
        var csv = new ByteArrayOutputStream();
        csv.writeBytes(HEADER.getBytes(StandardCharsets.UTF_8));
        orders.forEachReportRow((id, itemId, price) -> {
            try {
                if (!Order.ID.matcher(id).matches()) {
                    throw new IllegalArgumentException();
                }
                Order.checkText(itemId);
                Order.checkText(price);
            } catch (IllegalArgumentException unsafe) {
                audit.accept("export " + receipt + " INVALID_ROW " + Receipt.of("order", orders.applicantKey(), id));
                throw new InvalidRow();
            }
            String line = receipt + "," + id + "," + field(itemId) + "," + field(price) + "\r\n";
            csv.writeBytes(line.getBytes(StandardCharsets.UTF_8));
        });
        return csv.toByteArray();
    }

    private static String field(String value) {
        // Excel에서 수식으로 읽힐 수 있는 셀에만 따옴표 안쪽에 탭을 붙인다.
        String text = value.strip();
        boolean formula = "=+-@＝＋－＠".indexOf(text.charAt(0)) >= 0
                && !SIGNED_NUMBER.matcher(text).matches();
        if (!formula && value.indexOf(',') < 0 && value.indexOf(';') < 0 && value.indexOf('"') < 0) {
            return value;
        }
        return (formula ? "\"\t" : "\"") + value.replace("\"", "\"\"") + "\"";
    }
}
