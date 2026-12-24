package com.example.subscription.reconciliation.application.port;

/** 차이 유형(R09-02). */
public enum DifferenceCategory {
    MISSING,
    DUPLICATE,
    AMOUNT_MISMATCH,
    TIMING_DIFFERENCE,
    CUSTOMER_UNMATCHED
}
