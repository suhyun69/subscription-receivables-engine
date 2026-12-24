package com.example.subscription.payment.adapter.worker;

import java.util.concurrent.TimeUnit;

import com.example.subscription.payment.application.OverdueNotices;
import com.example.subscription.payment.application.PaymentProcessor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 결제의 주기 작업. 여러 프로세스가 함께 실행해도 같은 결제를 두 번 보내지 않는다. */
@Component
class PaymentJobs {

    private final PaymentProcessor processor;
    private final OverdueNotices overdue;

    PaymentJobs(PaymentProcessor processor, OverdueNotices overdue) {
        this.processor = processor;
        this.overdue = overdue;
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    void collect() {
        processor.collectDue();
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    void verify() {
        processor.verifyUnresolved();
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void closeFinished() {
        processor.closeFinished();
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void suspendUnpaidWaitingForMethod() {
        processor.suspendUnpaidWaitingForMethod();
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void notifyOverdue() {
        overdue.notifyOverdue();
    }
}
