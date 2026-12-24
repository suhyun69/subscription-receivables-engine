package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 청구 문서. */
public record InvoiceId(UUID value) {

    public InvoiceId {
        Objects.requireNonNull(value, "InvoiceId");
    }

    public static InvoiceId newId() {
        return new InvoiceId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
