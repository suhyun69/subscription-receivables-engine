package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 고객. 고객 원장은 외부에 있고 여기서는 번호만 쓴다. */
public record CustomerId(UUID value) {

    public CustomerId {
        Objects.requireNonNull(value, "CustomerId");
    }

    public static CustomerId newId() {
        return new CustomerId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
