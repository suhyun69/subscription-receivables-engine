package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 채권 변동 기록. */
public record MovementId(UUID value) {

    public MovementId {
        Objects.requireNonNull(value, "MovementId");
    }

    public static MovementId newId() {
        return new MovementId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
