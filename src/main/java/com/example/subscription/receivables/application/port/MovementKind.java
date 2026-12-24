package com.example.subscription.receivables.application.port;

/** 채권 변동의 종류. {@code P} 순확정액, {@code A} 유효 충당액, {@code W} 상각액 중 하나만 바꾼다(TD-09). */
public enum MovementKind {

    ORIGIN(Part.PRINCIPAL, 1),
    ADD_CHARGE(Part.PRINCIPAL, 1),
    REISSUE_CHARGE(Part.PRINCIPAL, 1),
    CREDIT(Part.PRINCIPAL, -1),
    VOID(Part.PRINCIPAL, -1),
    REVERSE_CREDIT(Part.PRINCIPAL, 1),
    REVERSE_ADD_CHARGE(Part.PRINCIPAL, -1),
    ALLOCATE(Part.ALLOCATED, -1),
    UNALLOCATE(Part.ALLOCATED, 1),
    WRITE_OFF(Part.WRITTEN_OFF, -1),
    REVERSE_WRITE_OFF(Part.WRITTEN_OFF, 1);

    /** 바꾸는 금액. */
    public enum Part { PRINCIPAL, ALLOCATED, WRITTEN_OFF }

    private final Part part;
    private final int balanceSign;

    MovementKind(Part part, int balanceSign) {
        this.part = part;
        this.balanceSign = balanceSign;
    }

    public Part part() {
        return part;
    }

    /** 미수잔액을 늘리면 1, 줄이면 -1. */
    public int balanceSign() {
        return balanceSign;
    }
}
