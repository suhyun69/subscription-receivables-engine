package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 거래. 한 트랜잭션에서 일어난 모든 변경이 이 번호로 묶인다. */
public record OperationId(UUID value) {

    public OperationId {
        Objects.requireNonNull(value, "OperationId");
    }

    public static OperationId newId() {
        return new OperationId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
