package com.example.subscription.common;

/** 업무 규칙 때문에 처리하지 않았다. 거래 안에서 던지면 그 거래의 모든 변경이 취소된다. */
public class BusinessException extends RuntimeException {

    private final ErrorCode code;

    public BusinessException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
