package eai.controller;

import eai.dto.OrderResult;
import eai.model.Order;
import eai.service.export.ExportService;

final class ResponseMessages {
    private ResponseMessages() {}

    static String describe(String status, int code, OrderResult result, boolean export) {
        return switch (status) {
            case "ACCEPTED", "ACCEPTED_WITH_WARNINGS" -> accepted(result, code);
            case "PENDING" -> "배송 DB에 반영할 차례를 기다리고 있습니다. 잠시 후 다시 조회하세요.";
            case "BLOCKED" -> "배송을 보류했습니다. 접수번호로 주문 정보와 기존 배송 기록을 확인하세요.";
            case "SENT" -> "배송 DB에 주문을 반영했습니다.";
            case "INCOMPLETE" -> incomplete(code, result);
            case "CONFLICT" -> "이 요청 키에 다른 주문이 기록돼 있습니다. 기존 주문과 원본 XML을 확인하세요.";
            case "ORDER_HISTORY_MISSING" -> "확정한 주문이 DB에 없습니다. 주문 DB와 번호 배정 기록을 대조하세요.";
            case "ORDER_NUMBERS_EXHAUSTED" -> "주문번호가 부족해 새 주문을 저장하지 않았습니다.";
            case "ORDER_NUMBERS_UNAVAILABLE" -> "번호 배정 기록을 읽거나 쓸 수 없습니다. 저장 건수와 기록 폴더의 권한을 확인하세요.";
            case "EXPECTED_XML" -> "Content-Type을 application/xml로 지정하고 파일의 문자 인코딩을 확인하세요.";
            case "TOO_LARGE" -> "주문 XML은 최대 1 MiB까지 보낼 수 있습니다.";
            case "INVALID_IDEMPOTENCY_KEY" -> "Idempotency-Key는 영문, 숫자, . _ : ~ - 조합으로 1~255자까지 한 번만 지정하세요.";
            case "INVALID" -> export ? "회계 요청의 본문은 비워 두고 Idempotency-Key 형식을 확인하세요." : "주문 XML의 필수 항목과 문자 인코딩을 확인하세요.";
            case "EXPORT_BUSY" -> "다른 회계 파일을 처리 중입니다. 잠시 후 같은 키로 다시 요청하세요.";
            case "READY" -> "회계 파일을 전송하지 못했습니다. 전송 경로와 권한을 확인한 뒤 같은 키로 다시 요청하세요.";
            case "SENDING" -> "전송 완료 기록이 없습니다. 다시 보내기 전에 접수번호로 전송 목록을 확인하세요.";
            case "UNCERTAIN" -> "회계 파일 전송 여부를 확인할 수 없습니다. 재전송하지 말고 접수번호로 전송 목록을 확인하세요.";
            case "JOURNAL_UNAVAILABLE" -> "회계 파일이나 전송 기록을 확인할 수 없습니다. 기록을 지우지 말고 원본과 권한을 확인하세요.";
            case "REPORT_QUERY_FAILED" -> "회계 목록을 조회하지 못했습니다. 주문 DB 연결을 확인한 뒤 같은 키로 다시 요청하세요.";
            case "INVALID_REPORT_ROW" -> "회계 파일을 만들 수 없습니다. INVALID_ROW 로그로 주문번호, 상품번호와 가격을 확인하세요.";
            case "DB_UNAVAILABLE" -> "주문을 조회할 수 없습니다. DB 연결을 확인한 뒤 다시 조회하세요.";
            case "METHOD" -> "요청 방식을 확인하세요. 응답의 Allow 헤더에 허용된 방식이 표시됩니다.";
            case "LOCAL_API_ONLY" -> "같은 PC에서 주소에 쿼리 문자열을 붙이지 않고 요청하세요.";
            case "UNKNOWN" -> "주문은 있지만 배송 상태를 확인할 수 없습니다. 접수번호로 주문 DB의 상태값을 확인하세요.";
            case "ORDER_NOT_FOUND" -> "주문을 찾지 못했습니다. 접수 결과의 주문번호를 확인하세요.";
            case "ROUTE_NOT_FOUND" -> "지원하지 않는 요청 경로입니다. 주소를 확인하세요.";
            default -> "요청을 처리하지 못했습니다. 응답 헤더의 X-Trace-Id로 로그를 확인하세요.";
        };
    }

    private static String accepted(OrderResult result, int code) {
        String summary = code == 201
                ? "상품 " + result.totalItems() + "건 중 주문 " + result.savedItems() + "건의 저장을 확인했습니다."
                : "이미 접수한 주문 " + result.savedItems() + "건입니다. 새 주문은 추가하지 않았습니다.";
        if (result.unmatchedItems() > 0) {
            summary += " 고객 정보가 없는 상품 " + result.unmatchedItems() + "건은 배송 보류 대상입니다.";
        }
        if (result.unusedHeaders() > 0) {
            summary += " 상품과 연결되지 않은 고객 정보가 " + result.unusedHeaders() + "건 있습니다.";
        }
        return summary;
    }

    static String sent(ExportService.Action action) {
        return switch (action) {
            case GENERATED -> "주문 목록을 조회해 새 CSV를 보냈습니다.";
            case RETRIED -> "처음 만든 CSV를 보냈습니다. 그 뒤에 접수한 주문은 포함되지 않습니다.";
            case REPLAYED -> "이미 전송한 회계 파일입니다. 다시 보내지 않았습니다.";
        };
    }

    private static String incomplete(int code, OrderResult result) {
        if (result == null) {
            return "요청 본문을 끝까지 읽지 못했습니다. 같은 키와 원본 파일로 다시 요청하세요.";
        }
        if (result.totalItems() == 0) {
            return "주문할 상품이 없습니다. XML에 ITEM을 추가하세요.";
        }
        if ("ORDER_COMMIT_UNKNOWN".equals(result.failure())) {
            return "주문 저장 여부가 불분명합니다. 같은 키와 원본 파일로 다시 요청하세요.";
        }
        return switch (code) {
            case 409 -> "기존 주문과 내용이 다릅니다. 해당 주문번호와 원본 XML을 대조하세요.";
            case 422 -> lengthError(result);
            default -> "주문 처리를 마치지 못했습니다. DB 연결을 확인한 뒤 같은 키와 원본 파일로 다시 요청하세요.";
        };
    }

    private static String lengthError(OrderResult result) {
        for (var row : result.rows()) {
            if (row.status() == Order.Outcome.FIELD_TOO_LONG) {
                return "XML의 " + row.itemIndex() + "번째 상품에 저장 한도를 넘는 값이 있습니다. 상품과 고객 정보의 바이트 수를 확인하세요.";
            }
        }
        return "저장 한도를 넘는 값이 있지만 상품 순번을 확인할 수 없습니다. XML의 각 항목이 차지하는 바이트 수를 확인하세요.";
    }
}
