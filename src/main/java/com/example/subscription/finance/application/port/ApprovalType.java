package com.example.subscription.finance.application.port;

/** 승인이 필요한 거래(Q04). */
public enum ApprovalType {
    CREDIT,
    ADD_CHARGE,
    VOID_INVOICE,
    WRITE_OFF,
    REVERSE_WRITE_OFF,
    REVERSE_RECEIPT,
    REFUND
}
