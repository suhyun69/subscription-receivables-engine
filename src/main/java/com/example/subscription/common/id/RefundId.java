package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 환불 요청. */
public record RefundId(UUID value) {

    public RefundId {
        Objects.requireNonNull(value, "RefundId");
    }

    public static RefundId newId() {
        return new RefundId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
