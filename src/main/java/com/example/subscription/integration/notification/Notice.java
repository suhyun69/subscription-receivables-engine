package com.example.subscription.integration.notification;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;

/**
 * 고객에게 보낼 안내.
 *
 * @param eventId 다시 보내도 바뀌지 않는다. 발송사가 이 번호로 중복을 거른다
 */
public record Notice(EventId eventId, CustomerId customerId, String templateVersion, String content) {
}
