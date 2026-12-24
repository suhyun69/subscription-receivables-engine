package com.example.subscription.payment.adapter.worker;

import com.example.subscription.integration.application.port.InboxHandler;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.payment.application.PaymentProcessor;
import com.example.subscription.payment.application.port.PaymentProvider;
import org.springframework.stereotype.Component;

/** 결제사가 보낸 결제 결과 알림. 요청 번호만 쓰고 결과는 결제사에 다시 조회한다. */
@Component
class PaymentWebhookHandler implements InboxHandler {

    private final PaymentProvider provider;
    private final PaymentProcessor processor;

    PaymentWebhookHandler(PaymentProvider provider, PaymentProcessor processor) {
        this.provider = provider;
        this.processor = processor;
    }

    @Override
    public boolean supports(InboxMessage message) {
        return message.source().equals(provider.code()) && message.payload().path("type").asString("").equals("PAYMENT");
    }

    @Override
    public Outcome handle(InboxMessage message) {
        String requestKey = message.payload().path("requestKey").asString("");
        if (requestKey.isEmpty()) {
            return Outcome.NEEDS_REVIEW;
        }
        return switch (processor.receive(requestKey)) {
            case REFLECTED -> Outcome.PROCESSED;
            case NEEDS_REVIEW -> Outcome.NEEDS_REVIEW;
            // 예외를 던지면 나중에 다시 불린다.
            case STILL_UNKNOWN -> throw new IllegalStateException("결제 결과를 아직 알 수 없다: " + message.eventId());
        };
    }
}
