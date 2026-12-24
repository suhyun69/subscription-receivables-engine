package com.example.subscription.common.id;

import java.util.Objects;
import java.util.UUID;

/** 외부로 전달하는 이벤트. 다시 보내도 바뀌지 않는다. */
public record EventId(UUID value) {

    public EventId {
        Objects.requireNonNull(value, "EventId");
    }

    public static EventId newId() {
        return new EventId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
