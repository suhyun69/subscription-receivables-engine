package com.example.subscription.integration.inbox;

import java.time.Instant;

/** 담당자가 보는 수신 기록. 내용은 개인정보가 섞일 수 있어 보이지 않는다. */
public record InboxEntry(String source, String eventId, InboxStatus status, int attempts, String lastError,
        Instant receivedAt, Instant processedAt) {
}
