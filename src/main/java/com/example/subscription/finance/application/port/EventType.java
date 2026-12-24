package com.example.subscription.finance.application.port;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.subscription.application.port.Subscription;

/** 외부로 전달하는 업무 결과(TD-15). {@code notifiesCustomer}면 고객 안내도 함께 요청한다. 금액 이름은 {@link DomainEvent}를 따른다. */
public enum EventType {

    SUBSCRIPTION_CHANGED("Subscription", false),
    SUBSCRIPTION_SUSPENDED("Subscription", true),
    ENTITLEMENT_CHANGED("Subscription", false),
    CHANGE_HELD("Subscription", false),
    INVOICE_ISSUED("Invoice", true),
    INVOICE_ADJUSTED("Invoice", true),
    INVOICE_VOIDED("Invoice", true),
    RECEIVABLE_OPENED("Receivable", false),
    RECEIVABLE_ADJUSTED("Receivable", false),
    RECEIVABLE_SETTLED("Receivable", true),
    RECEIVABLE_REOPENED("Receivable", false),
    RECEIVABLE_OVERDUE("Receivable", true),
    RECEIVABLE_WRITTEN_OFF("Receivable", false),
    PAYMENT_SUCCEEDED("PaymentAttempt", true),
    PAYMENT_FAILED("PaymentAttempt", true),
    PAYMENT_UNKNOWN("PaymentAttempt", false),
    RECEIPT_RECORDED("Receipt", false),
    RECEIPT_RETURNED("Receipt", false),
    ALLOCATION_APPLIED("Allocation", false),
    ALLOCATION_REVERSED("Allocation", false),
    REFUND_SUCCEEDED("Refund", true),
    REFUND_FAILED("Refund", false);

    private final String aggregateType;
    private final boolean notifiesCustomer;

    EventType(String aggregateType, boolean notifiesCustomer) {
        this.aggregateType = aggregateType;
        this.notifiesCustomer = notifiesCustomer;
    }

    public String aggregateType() {
        return aggregateType;
    }

    public boolean notifiesCustomer() {
        return notifiesCustomer;
    }
}
