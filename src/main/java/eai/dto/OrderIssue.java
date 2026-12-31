package eai.dto;

/** index는 원본 XML의 해당 태그를 1부터 센 순번이다. */
public record OrderIssue(String code, int index, String message) {
    public OrderIssue(String code, int index) {
        this(
                code,
                index,
                switch (code) {
                    case "MISSING_HEADER" -> "이 상품의 고객 ID와 일치하는 HEADER가 없습니다. 이름과 주소를 확인하세요.";
                    case "UNUSED_HEADER" -> "이 고객 ID에 해당하는 상품이 없습니다.";
                    case "ORDER_NUMBERS_EXHAUSTED" -> "상품에 배정할 주문번호가 부족합니다.";
                    case "ORDER_HISTORY_MISSING" -> "배정 기록과 일치하는 주문이 DB에 없습니다.";
                    case "NOT_PROCESSED" -> "앞선 오류로 이 상품을 처리하지 못했습니다.";
                    default -> "주문번호 배정 기록을 확인하세요.";
                });
    }
}
