package com.example.subscription.integration.notification;

import com.example.subscription.integration.delivery.OutboxEvent;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 안내 문구. 같은 이벤트는 다시 만들어도 같은 내용이다. 문구를 바꾸면 {@link #VERSION}도 바꾼다.
 *
 * <p>이벤트가 확인해 준 사실만 적는다. 금액이나 문서 번호가 이벤트에 없으면 그 부분을 뺀다.
 */
@Component
class NoticeTemplate {

    static final String VERSION = "v1";

    String render(OutboxEvent event) {
        JsonNode payload = event.payload();
        return switch (event.type()) {
            case SUBSCRIPTION_SUSPENDED -> "구독 이용이 정지되었습니다. 이미 청구된 금액은 그대로 남아 있습니다.";
            case INVOICE_ISSUED -> "청구서가 발행되었습니다." + document(payload) + amount(" 청구 금액: ", payload);
            case INVOICE_ADJUSTED -> switch (payload.path("kind").asString("")) {
                case "CREDIT_NOTE" -> "청구 금액이 감액되었습니다." + document(payload) + amount(" 감액 금액: ", payload);
                case "DEBIT_NOTE" -> "추가 청구가 발행되었습니다." + document(payload) + amount(" 추가 금액: ", payload);
                default -> "청구 금액이 조정되었습니다." + document(payload);
            };
            case INVOICE_VOIDED -> "청구가 취소되었습니다." + document(payload);
            // 상각이나 취소로 끝난 것을 납부했다고 알리지 않는다.
            case RECEIVABLE_SETTLED -> payload.path("closureReason").asString("").equals("PAID")
                    ? "청구 금액이 모두 납부되었습니다." : "청구 건의 처리가 종료되었습니다.";
            case RECEIVABLE_OVERDUE -> "납부기한이 지난 청구 금액이 있습니다." + balance(payload);
            case PAYMENT_SUCCEEDED -> "결제가 완료되었습니다." + amount(" 결제 금액: ", payload);
            case PAYMENT_FAILED -> "결제가 승인되지 않았습니다." + amount(" 결제 요청 금액: ", payload)
                    + " 결제수단을 변경하거나 직접 납부해 주세요.";
            case REFUND_SUCCEEDED -> "환불이 완료되었습니다." + amount(" 환불 금액: ", payload);
            default -> throw new IllegalStateException("고객 안내 문구가 없는 이벤트다: " + event.type());
        };
    }

    private static String document(JsonNode payload) {
        String number = payload.path("documentNo").asString("");
        return number.isEmpty() ? "" : " 문서 번호: " + number + ".";
    }

    /** 이벤트마다 {@code amount}와 {@code amountMinor}를 섞어 쓴다. */
    private static String amount(String label, JsonNode payload) {
        return won(label, payload.has("amountMinor") ? payload.get("amountMinor") : payload.path("amount"));
    }

    private static String balance(JsonNode payload) {
        return won(" 남은 금액: ", payload.path("balanceMinor"));
    }

    private static String won(String label, JsonNode value) {
        // 감액과 취소 문서의 금액이 음수로 와도 고객에게는 크기만 보인다.
        return value.isIntegralNumber() ? label + "%,d원.".formatted(Math.abs(value.longValue())) : "";
    }
}
