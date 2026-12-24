package com.example.subscription.finance.adjustment;

import java.util.ArrayList;
import java.util.List;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/** 줄어든 순확정액을 넘는 상각과 충당을 되돌린다. 원장이 음수를 거부하므로 순확정액을 줄이기 전에 부른다. */
@Component
class ExcessRelease {

    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final ReceiptQueries receipts;
    private final ReceiptLedger receiptLedger;

    ExcessRelease(ReceivableQueries receivables, ReceivableLedger ledger, ReceiptQueries receipts, ReceiptLedger receiptLedger) {
        this.receivables = receivables;
        this.ledger = ledger;
        this.receipts = receipts;
        this.receiptLedger = receiptLedger;
    }

    /** @param remaining 되돌리고 남은 금액. 0보다 크다 */
    record WriteOffLeft(MovementId id, Money remaining) {
    }

    /** 충당을 풀어 미충당으로 남은 돈. */
    record Released(ReceiptId receiptId, Money amount) {
    }

    /** 아직 되돌릴 수 있는 상각. 가장 최근 것부터다. */
    @TlaVariable("R07.wo")
    List<WriteOffLeft> writeOffsLeft(ReceivableId id) {
        List<Movement> movements = receivables.movements(id);
        return movements.reversed().stream()
                .filter(movement -> movement.kind() == MovementKind.WRITE_OFF)
                .map(writeOff -> new WriteOffLeft(writeOff.id(), movements.stream()
                        .filter(movement -> writeOff.id().equals(movement.reverses()))
                        .map(Movement::amount)
                        .reduce(writeOff.amount().negate(), Money::minus)))
                .filter(left -> left.remaining().positive())
                .toList();
    }

    /** 상각을 먼저, 그다음 가장 최근 충당부터 되돌린다(Q05). 돌려주는 순서도 푼 순서다. */
    List<Released> release(OperationContext context, AdjustmentEffect effect) {
        ReceivableId id = effect.receivableId();
        Money left = effect.reversedWriteOff();
        for (WriteOffLeft writeOff : writeOffsLeft(id)) {
            Money amount = left.min(writeOff.remaining());
            if (amount.positive()) {
                ledger.post(context, id, NewMovement.reverseWriteOff(amount, writeOff.id()));
                left = left.minus(amount);
            }
        }
        requireDone(left);

        var released = new ArrayList<Released>();
        left = effect.releasedAllocation();
        for (Allocation allocation : receipts.effectiveAllocationsOf(id)) {
            Money amount = left.min(allocation.effective());
            if (amount.positive()) {
                AllocationId reversal = receiptLedger.reverseAllocation(context, allocation.id(), amount, context.reason());
                ledger.post(context, id, NewMovement.ofAllocation(MovementKind.UNALLOCATE, amount, reversal));
                released.add(new Released(allocation.receiptId(), amount));
                left = left.minus(amount);
            }
        }
        requireDone(left);
        return released;
    }

    /** 푼 돈을 같은 채권에 다시 충당한다(Q22). 먼저 충당했던 돈부터 써서 최근 것이 미충당으로 남는다. */
    void allocateAgain(OperationContext context, ReceivableId id, List<Released> released, Money total) {
        Money left = total;
        for (Released money : released.reversed()) {
            Money amount = left.min(money.amount());
            if (amount.positive()) {
                AllocationId allocation = receiptLedger.allocate(context, money.receiptId(), id, amount, context.reason());
                ledger.post(context, id, NewMovement.ofAllocation(MovementKind.ALLOCATE, amount, allocation));
                left = left.minus(amount);
            }
        }
        requireDone(left);
    }

    private static void requireDone(Money left) {
        if (!left.zero()) {
            throw new IllegalStateException("채권의 금액이 상각이나 충당 기록의 합과 다르다: " + left.amount());
        }
    }
}
