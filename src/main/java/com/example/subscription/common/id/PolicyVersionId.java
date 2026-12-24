package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 정책 버전. */
public record PolicyVersionId(UUID value) {

    public PolicyVersionId {
        Objects.requireNonNull(value, "PolicyVersionId");
    }

    public static PolicyVersionId newId() {
        return new PolicyVersionId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
