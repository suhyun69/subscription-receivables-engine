package com.example.subscription.receivables.application.port;

/** 잔액에서 계산하는 회수 상태(TD-09). 따로 저장하거나 고칠 수 없다(R05-08). */
public enum CollectionState {
    OPEN,
    PARTIALLY_PAID,
    /** 충당액이 순확정액과 같고 0보다 크다. */
    PAID,
    /** 상각을 포함해 끝났다. */
    CLOSED_WRITTEN_OFF,
    /** 취소나 차감으로 끝났다. */
    CLOSED_ADJUSTED,
    /** 0원으로 확정했다(Q19). */
    ZERO_CHARGE
}
