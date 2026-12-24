package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 결제 시도. */
public record AttemptId(UUID value) {

    public AttemptId {
        Objects.requireNonNull(value, "AttemptId");
    }

    public static AttemptId newId() {
        return new AttemptId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
