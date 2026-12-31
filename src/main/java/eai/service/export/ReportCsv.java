package eai.service.export;

import eai.model.Order;
import eai.model.Receipt;
import eai.repository.OrderRepository;
import java.io.ByteArrayOutputStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.function.Consumer;

public final class ReportCsv {
    private static final String HEADER = "report_id,order_id,item_id,price\r\n";

    private ReportCsv() {}

    // 이전 검증값은 파일 내용만 확인하므로 CSV에 기록한 접수번호도 대조한다.
    static boolean belongsTo(byte[] data, String receipt) {
        String csv = new String(data, StandardCharsets.UTF_8);
        String prefix = receipt + ",";
        return csv.startsWith(HEADER + prefix) && csv.lines().skip(1).allMatch(line -> line.startsWith(prefix));
    }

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
                Order.checkReportField(itemId);
                Order.checkReportField(price);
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
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
