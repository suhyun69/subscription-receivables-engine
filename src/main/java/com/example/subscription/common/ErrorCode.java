package com.example.subscription.common;

/** 업무 오류. 이름이 그대로 API 응답의 {@code code}가 된다. */
public enum ErrorCode {

    INVALID_REQUEST(400),
    FORBIDDEN(403),
    NOT_FOUND(404),

    /** 같은 요청 번호에 내용이 다르다(Q25). */
    IDEMPOTENCY_CONFLICT(409),
    /** 읽은 뒤에 다른 처리가 먼저 끝났다. 다시 읽고 판단해야 한다. */
    VERSION_CONFLICT(409),
    /** 확인한 예상 결과와 지금 계산한 결과가 다르다(Q30). */
    PREVIEW_STALE(409),
    /** 미수잔액이나 미충당 수납금이 모자란다. */
    BALANCE_CHANGED(409),
    /** 지금 상태에서 허용되지 않는 처리다. */
    INVALID_STATE(409),
    /** 결과를 모르는 결제나 환불이 있다. */
    RESULT_PENDING(409),
    /** 승인된 상태가 아니다. */
    NOT_APPROVED(409),
    /** 결제와 환불 요청이 멈춰 있다(Q27). */
    EXTERNAL_REQUESTS_STOPPED(409);

    private final int httpStatus;

    ErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
