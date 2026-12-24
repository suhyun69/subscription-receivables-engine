package com.example.subscription.finance.application.port;

import java.time.LocalDate;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;

/**
 * 거래 요청.
 *
 * @param requestKey 요청 번호(Q25). 운영자 요청이면 {@code Idempotency-Key} 헤더, 작업 프로세스면
 *                   {@code finalize:구독:회차}처럼 같은 일을 다시 해도 같은 값
 * @param payload    요청 내용. 같은 번호에 이 값이 다르면 거부한다. JSON으로 바꿀 수 있어야 하고,
 *                   순서가 정해지지 않은 {@code Set}은 넣지 않는다
 * @param customerId 잠글 고객. 고객의 자료를 읽거나 쓰는 거래면 반드시 있어야 하고, 요금제 등록이나
 *                   입금자를 모르는 수납처럼 고객이 없을 때만 {@code null}
 * @param occurredOn 실제로 일어난 날. {@code null}이면 오늘
 * @param reason     사유. 사람이 한 처리면 적는다
 */
public record OperationCommand(OperationType type, String requestKey, Object payload, Actor actor,
        CustomerId customerId, LocalDate occurredOn, String reason) {

    public OperationCommand {
        java.util.Objects.requireNonNull(type, "type");
        java.util.Objects.requireNonNull(payload, "payload");
        java.util.Objects.requireNonNull(actor, "actor");
        if (requestKey == null || requestKey.isBlank() || requestKey.length() > 200) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "요청 번호는 1~200자여야 한다");
        }
    }
}
