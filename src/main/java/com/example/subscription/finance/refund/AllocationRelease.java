package com.example.subscription.finance.refund;

import java.util.LinkedHashSet;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.payment.application.port.CollectionSchedule;
import org.springframework.stereotype.Component;

/** 이미 나갔거나 받은 적 없는 돈의 충당을 풀어 채권을 되살린다(R07-04). */
@Component
class AllocationRelease {

    private final ReceiptQueries receipts;
    private final Settlement settlement;
    private final CollectionSchedule collection;

    AllocationRelease(ReceiptQueries receipts, Settlement settlement, CollectionSchedule collection) {
        this.receipts = receipts;
        this.settlement = settlement;
        this.collection = collection;
    }

    /**
     * 이 수납의 가장 최근 충당부터 푼다(Q05). 되살아난 채권을 다시 결제할지는 담당자가 판단하므로 자동 회수를 멈춘다.
     * 이용정지도 하지 않는다.
     *
     * @param total 풀 금액. 0 이하면 아무것도 하지 않는다
     */
    void release(OperationContext context, ReceiptId id, Money total) {
        var revived = new LinkedHashSet<ReceivableId>();
        Money left = total.max(Money.ZERO);
        for (Allocation allocation : receipts.allocationsOf(id).reversed()) {
            Money amount = left.min(allocation.effective());
            if (amount.positive()) {
                settlement.reverseAllocation(context, allocation.id(), amount, context.reason());
                revived.add(allocation.receivableId());
                left = left.minus(amount);
            }
        }
        if (!left.zero()) {
            throw new IllegalStateException("수납의 충당액이 충당 기록의 합과 다르다: " + id);
        }
        revived.forEach(receivable -> collection.stop(context, receivable, context.reason()));
    }
}
