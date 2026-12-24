package com.example.subscription.billing.application.port;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.subscription.application.port.SubscriptionTerm;

/** 다른 모듈의 거래에 참여해 회차와 청구 문서를 저장한다. 채권은 건드리지 않는다. */
public interface BillingCommands {

    /** 확정하지 않은 회차를 만들거나 다시 계산한 날짜로 고친다. 같은 회차 번호면 새로 만들지 않는다(R03-01). */
    BillingCycle upsertPlanned(OperationContext context, SubscriptionId subscriptionId, CyclePlan plan);

    /**
     * 회차를 확정하고 원본 청구를 만든다. 이미 확정됐으면 거부한다(R03-02).
     *
     * @param dueDate         실제 확정일보다 빠르지 않은 납부기한(R02-10)
     * @param discountOrdinal 할인이 없으면 {@code null}
     */
    Invoice finalizeCycle(OperationContext context, CycleId cycleId, SubscriptionTerm term, Integer discountOrdinal,
            LocalDate dueDate, PricedCharge charge);

    /** 추가 청구. 새 회차를 만들지 않는다. */
    Invoice addDebitNote(OperationContext context, CycleId cycleId, LocalDate dueDate, List<InvoiceLine> lines, String reason);

    /** 차감. {@code amount}는 줄이는 금액이고 0보다 크다. */
    Invoice addCreditNote(OperationContext context, CycleId cycleId, Money amount, String reason);

    /**
     * 유효한 원본이나 대체 청구를 취소한다.
     *
     * @param remaining 추가 청구와 차감까지 합친 남은 순확정액. 이 금액만큼 취소한다
     */
    Invoice addVoidNote(OperationContext context, InvoiceId target, Money remaining, String reason);

    /** 취소된 청구를 대신하는 청구. 취소된 청구 하나에 하나만 만들 수 있다(R03-06). */
    Invoice addReplacement(OperationContext context, InvoiceId voided, LocalDate dueDate, PricedCharge charge, String reason);

    /** 요금제 변경으로 생긴 금액의 처리를 기록한다. 변경마다 한 번만 할 수 있다(R02-05). */
    void recordPlanChange(OperationContext context, ChangeId changeId, PlanChangeKind kind, Money amount, InvoiceId invoiceId);

    enum PlanChangeKind { ADD_CHARGE, CREDIT, NEXT_CYCLE }
}
