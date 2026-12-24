package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 승인 요청. */
public record ApprovalId(UUID value) {

    public ApprovalId {
        Objects.requireNonNull(value, "ApprovalId");
    }

    public static ApprovalId newId() {
        return new ApprovalId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
