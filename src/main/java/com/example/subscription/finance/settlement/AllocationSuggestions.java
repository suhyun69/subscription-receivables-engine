package com.example.subscription.finance.settlement;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/** 대상을 정하지 않은 입금의 충당 대상 제안(Q20). 아무것도 저장하지 않으며, 담당자가 확인해 충당을 따로 요청한다. */
@Component
class AllocationSuggestions {

    private final ReceiptQueries receipts;
    private final ReceivableQueries receivables;
    private final BusinessTime time;

    AllocationSuggestions(ReceiptQueries receipts, ReceivableQueries receivables, BusinessTime time) {
        this.receipts = receipts;
        this.receivables = receivables;
        this.time = time;
    }

    /**
     * @param remaining 제안대로 충당하고 남는 금액
     * @param lines     납부기한이 오래된 것부터다
     */
    record Suggestion(ReceiptId receiptId, Money available, Money remaining, List<Line> lines) {
    }

    /**
     * @param disputed 이의 제기 중이다. 담당자가 뺄지 정한다
     * @param amount   제안하는 금액. 앞의 채권에 다 쓰면 0이다
     */
    record Line(ReceivableId receivableId, SubscriptionId subscriptionId, LocalDate dueDate, boolean overdue,
            boolean disputed, Money balance, Money amount) {
    }

    /** @param excluded 담당자가 뺀 채권. 뺀 만큼 다음 채권에 제안한다 */
    Suggestion suggest(ReceiptId id, Set<ReceivableId> excluded, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        Receipt receipt = receipts.get(id);
        if (receipt.customerId() == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "고객을 확인하지 않은 수납은 충당할 수 없다");
        }
        Money remaining = receipt.available();
        var lines = new ArrayList<Line>();
        for (Receivable receivable : receivables.outstandingOf(receipt.customerId())) {
            if (excluded.contains(receivable.id())) {
                continue;
            }
            Money amount = remaining.min(receivable.balance());
            remaining = remaining.minus(amount);
            lines.add(new Line(receivable.id(), receivable.subscriptionId(), receivable.dueDate(),
                    receivable.overdueOn(time.today()), receivable.disputed(), receivable.balance(), amount));
        }
        return new Suggestion(id, receipt.available(), remaining, lines);
    }
}
