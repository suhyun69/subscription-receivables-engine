package com.example.subscription.integration.application.port;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

/** 저장된 외부 메시지. 서명은 이미 확인했다. */
public record InboxMessage(String source, String eventId, JsonNode payload, Instant receivedAt) {
}
