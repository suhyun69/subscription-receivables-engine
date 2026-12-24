package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 구독의 예약 변경. */
public record ChangeId(UUID value) {

    public ChangeId {
        Objects.requireNonNull(value, "ChangeId");
    }

    public static ChangeId newId() {
        return new ChangeId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
