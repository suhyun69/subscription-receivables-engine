package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 결제수단. */
public record PaymentMethodId(UUID value) {

    public PaymentMethodId {
        Objects.requireNonNull(value, "PaymentMethodId");
    }

    public static PaymentMethodId newId() {
        return new PaymentMethodId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
