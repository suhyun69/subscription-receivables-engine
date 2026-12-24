package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 충당 기록. 취소 기록도 자기 번호를 가진다. */
public record AllocationId(UUID value) {

    public AllocationId {
        Objects.requireNonNull(value, "AllocationId");
    }

    public static AllocationId newId() {
        return new AllocationId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
