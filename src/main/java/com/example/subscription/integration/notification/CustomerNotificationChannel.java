package com.example.subscription.integration.notification;

import java.time.Instant;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.integration.delivery.DeliveryChannel;
import com.example.subscription.integration.delivery.Destination;
import com.example.subscription.integration.delivery.OutboxEvent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** 업무 결과를 고객 안내로 보내고, 보낸 내용과 시점을 전달 완료와 함께 저장한다. */
@Component
class CustomerNotificationChannel implements DeliveryChannel {

    private final ObjectProvider<NotificationSender> sender;
    private final NoticeTemplate template;
    private final NotificationLog log;
    private final BusinessTime time;

    CustomerNotificationChannel(ObjectProvider<NotificationSender> sender, NoticeTemplate template, NotificationLog log,
            BusinessTime time) {
        this.sender = sender;
        this.template = template;
        this.log = log;
        this.time = time;
    }

    @Override
    public Destination destination() {
        return Destination.CUSTOMER_NOTIFICATION;
    }

    @Override
    public boolean available() {
        return sender.getIfAvailable() != null;
    }

    @Override
    public Runnable deliver(OutboxEvent event) {
        var notice = new Notice(event.eventId(), event.customerId(), NoticeTemplate.VERSION, template.render(event));
        NotificationSender vendor = sender.getObject();
        vendor.send(notice);
        Instant sentAt = time.now();
        return () -> log.record(notice, vendor.channel(), sentAt);
    }
}
