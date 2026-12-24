package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 채권. */
public record ReceivableId(UUID value) {

    public ReceivableId {
        Objects.requireNonNull(value, "ReceivableId");
    }

    public static ReceivableId newId() {
        return new ReceivableId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
