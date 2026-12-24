package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 요금제 버전. */
public record PlanVersionId(UUID value) {

    public PlanVersionId {
        Objects.requireNonNull(value, "PlanVersionId");
    }

    public static PlanVersionId newId() {
        return new PlanVersionId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
