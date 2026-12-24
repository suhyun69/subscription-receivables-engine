package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 요금제. */
public record PlanId(UUID value) {

    public PlanId {
        Objects.requireNonNull(value, "PlanId");
    }

    public static PlanId newId() {
        return new PlanId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
