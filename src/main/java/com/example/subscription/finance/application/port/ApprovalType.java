package com.example.subscription.finance.application.port;

/** 승인이 필요한 거래(Q04). */
public enum ApprovalType {
    CREDIT,
    /** 잘못한 감액을 되돌린다(Q41). */
    REVERSE_CREDIT,
    ADD_CHARGE,
    VOID_INVOICE,
    WRITE_OFF,
    REVERSE_WRITE_OFF,
    /** 잘못 등록한 입금의 수납 취소(Q44). */
    REVERSE_RECEIPT,
    REFUND,
    /** 반영하지 못한 차지백이나 강제 취소를 반영하거나 환불 차단을 푼다(Q49). */
    RESOLVE_HELD_RETURN
}
