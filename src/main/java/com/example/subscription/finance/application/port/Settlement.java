package com.example.subscription.finance.application.port;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;

/** 확인된 돈의 수납과 충당(finance.settlement). 충당과 취소를 두 원장에 나눠 기록하지 말고 이 포트를 부른다. */
public interface Settlement {

    /**
     * 확인된 결제를 수납하고 그 채권의 남은 잔액까지만 충당한다. 나머지는 미충당으로 남는다(Q03).
     * 같은 외부 거래가 이미 반영됐으면 아무것도 바꾸지 않고 그 수납을 돌려준다(R03-05).
     */
    ReceiptId settleConfirmedPayment(OperationContext context, NewReceipt receipt, ReceivableId target);

    /**
     * 수납금을 채권에 충당한다. 수납과 채권 원장에 함께 기록하고, 그 구독의 미수가 없어지면 미납 정지를 푼다(R05-04, Q07).
     * 한도를 넘으면 거부한다(R08-05).
     */
    AllocationId allocate(OperationContext context, ReceiptId receiptId, ReceivableId receivableId, Money amount, String reason);

    /**
     * 충당을 전부나 일부 취소해 미충당으로 돌린다. 수납과 채권 원장에 함께 기록한다(R05-07). 자동 회수와 이용정지는
     * 다시 시작하지 않는다(Q39).
     *
     * @return 취소 기록의 번호
     */
    AllocationId reverseAllocation(OperationContext context, AllocationId id, Money amount, String reason);

    /**
     * 돈을 내거나 감액·취소해 미수를 줄인 거래에서 부른다. 저장하기 직전에 그 구독의 미수가 없으면 미납 정지를 푼다(Q07, Q38).
     * 상각에는 부르지 않는다. 상각으로 미수가 없어진 구독은 담당자가 판단해 푼다.
     */
    void restoreIfCleared(OperationContext context, SubscriptionId id);
}
