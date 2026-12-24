package com.example.subscription.integration.delivery;

public enum DeliveryStatus {
    /** 보낼 차례를 기다리거나 보내는 중이다. */
    PENDING,
    ACKED,
    /** 다섯 번 실패해 담당자 목록에 올랐다. */
    DEAD,
    /** 담당자가 사유를 적고 끝냈다. */
    HANDLED
}
