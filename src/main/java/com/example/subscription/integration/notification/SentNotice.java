package com.example.subscription.integration.notification;

import java.time.Instant;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;

/** 고객에게 보낸 안내의 기록(R06-06). */
public record SentNotice(EventId eventId, CustomerId customerId, String channel, String templateVersion, String content,
        Instant sentAt) {
}
