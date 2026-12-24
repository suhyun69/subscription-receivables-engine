package com.example.subscription.finance.application.port;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;

/** 확인된 돈의 수납과 충당(finance.settlement). */
public interface Settlement {

    /**
     * 확인된 결제를 수납하고 그 채권의 남은 잔액까지만 충당한다. 나머지는 미충당으로 남는다(Q03).
     * 같은 외부 거래가 이미 반영됐으면 아무것도 바꾸지 않고 그 수납을 돌려준다(R03-05).
     */
    ReceiptId settleConfirmedPayment(OperationContext context, NewReceipt receipt, ReceivableId target);
}
