package com.example.subscription.finance.application.port;

public enum ApprovalStatus {
    PENDING,
    APPROVED,
    REJECTED,
    CANCELLED,
    /** 요청한 뒤 잔액이나 금액이 바뀌었다. 새로 요청해야 한다. */
    STALE,
    EXECUTED
}
