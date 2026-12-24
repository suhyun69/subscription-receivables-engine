package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 청구 회차. */
public record CycleId(UUID value) {

    public CycleId {
        Objects.requireNonNull(value, "CycleId");
    }

    public static CycleId newId() {
        return new CycleId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
