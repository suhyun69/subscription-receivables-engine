package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 수납. */
public record ReceiptId(UUID value) {

    public ReceiptId {
        Objects.requireNonNull(value, "ReceiptId");
    }

    public static ReceiptId newId() {
        return new ReceiptId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
