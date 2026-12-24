package com.example.subscription.finance.adjustment;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.ReceivableEvents;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import org.springframework.stereotype.Component;

/** 확정한 회차에 돈을 더 청구한다. 감액의 정정과 운영자의 추가 청구가 함께 쓴다(Q41). */
@Component
class AdditionalCharge {

    /** 기한이 지나고 미수가 없는 채권이면 며칠 뒤가 기한인가. 업그레이드의 추가 청구와 같은 값이다(Q33, Q42). */
    private static final int ADDITIONAL_CHARGE_DUE_DAYS = 7;

    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final BillingQueries invoices;
    private final BillingCommands billing;
    private final SubscriptionQueries subscriptions;
    private final CollectionSchedule schedule;
    private final BusinessTime time;

    AdditionalCharge(ReceivableQueries receivables, ReceivableLedger ledger, BillingQueries invoices, BillingCommands billing,
            SubscriptionQueries subscriptions, CollectionSchedule schedule, BusinessTime time) {
        this.receivables = receivables;
        this.ledger = ledger;
        this.invoices = invoices;
        this.billing = billing;
        this.subscriptions = subscriptions;
        this.schedule = schedule;
        this.time = time;
    }

    /** 추가 청구 문서로 원장에 남길 변동을 만든다. */
    interface MovementOf {
        NewMovement of(InvoiceId debitNote);
    }

    /** 금액이 같아도 청구가 취소되거나 대체됐으면 다시 승인받는다. */
    String observedState(ReceivableId id) {
        Receivable receivable = receivables.get(id);
        return receivable.observedState() + ",invoice="
                + invoices.effectiveInvoice(receivable.cycleId()).map(invoice -> invoice.id().toString()).orElse("NONE");
    }

    /** 오늘 실행하면 바뀌는 금액과 납부기한. 유효한 청구가 없으면 더 청구할 수 없으므로 거부한다. */
    AdjustmentEffect effect(ReceivableId id, Money amount) {
        Receivable receivable = receivables.get(id);
        if (invoices.effectiveInvoice(receivable.cycleId()).isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "취소된 청구에는 추가로 청구할 수 없다. 재발행해야 한다");
        }
        return AdjustmentEffect.addPrincipal(receivable, amount, dueDate(receivable, time.today()));
    }

    /**
     * 추가 청구 문서를 만들고 원장에 기록한 뒤 자동결제를 다시 예약한다. 납부기한은 승인한 날이 아니라 실행한 날로 정한다.
     *
     * @param description 청구 문서에 보이는 항목 이름
     */
    @TlaAction("R04.AddCharge")
    void charge(OperationContext context, ReceivableId id, Money amount, String description, Adjustment adjustment,
            MovementOf movement) {
        Receivable before = receivables.get(id);
        LocalDate dueDate = dueDate(before, context.today());
        if (dueDate.isAfter(before.dueDate())) {
            ledger.extendDueDate(context, id, dueDate);
        }
        Invoice note = billing.addDebitNote(context, before.cycleId(), dueDate,
                List.of(new InvoiceLine(InvoiceLine.Type.ADJUSTMENT, amount, null, null, description)), context.reason());
        ledger.post(context, id, movement.of(note.id()));
        Receivable after = receivables.get(id);
        collectAgain(context, after);
        ReceivableEvents.adjusted(context, adjustment, before, after);
    }

    /**
     * 받을 돈이 다시 생긴 날에 남은 횟수 안에서 자동결제를 다시 예약한다(Q37, Q42). 회수 정책은 그 회차를 확정한 계약의 것이다.
     */
    void collectAgain(OperationContext context, Receivable receivable) {
        LocalDate serviceStart = invoices.cycle(receivable.cycleId()).plan().period().start();
        schedule.reopen(context, receivable.id(), receivable.customerId(),
                subscriptions.termOn(receivable.subscriptionId(), serviceStart).dunningPolicyId(), context.today());
    }

    /** 미수가 남았으면 기한을 그대로 둔다. 늦추면 추가 청구로 연체가 풀린다(Q33). */
    private static LocalDate dueDate(Receivable before, LocalDate today) {
        boolean extend = today.isAfter(before.dueDate()) && before.balance().zero();
        return extend ? today.plusDays(ADDITIONAL_CHARGE_DUE_DAYS) : before.dueDate();
    }
}
