package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 대사 차이 건. */
public record CaseId(UUID value) {

    public CaseId {
        Objects.requireNonNull(value, "CaseId");
    }

    public static CaseId newId() {
        return new CaseId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
