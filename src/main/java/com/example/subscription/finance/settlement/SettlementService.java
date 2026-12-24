package com.example.subscription.finance.settlement;

import java.util.List;
import java.util.Set;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.PostingDates;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import org.springframework.stereotype.Service;

/**
 * 확인된 돈의 수납과 충당. 수납과 채권 원장에 언제나 같은 거래로 기록한다(R05-04).
 * 한도는 고객 락을 잡은 뒤 두 원장이 각각 확인한다(R08-05).
 */
@Service
class SettlementService implements Settlement {

    private static final String PAYMENT_REASON = "확인된 결제를 그 채권에 충당";

    private final Operations operations;
    private final ReceiptLedger receiptLedger;
    private final ReceiptQueries receipts;
    private final ReceivableLedger receivableLedger;
    private final ReceivableQueries receivables;
    private final SubscriptionCommands subscriptions;

    SettlementService(Operations operations, ReceiptLedger receiptLedger, ReceiptQueries receipts,
            ReceivableLedger receivableLedger, ReceivableQueries receivables, SubscriptionCommands subscriptions) {
        this.operations = operations;
        this.receiptLedger = receiptLedger;
        this.receipts = receipts;
        this.receivableLedger = receivableLedger;
        this.receivables = receivables;
        this.subscriptions = subscriptions;
    }

    /** 채권 하나에 충당할 금액. */
    record Line(ReceivableId receivableId, Money amount) {
    }

    /**
     * 처리한 뒤의 수납.
     *
     * @param available   더 충당하거나 환불할 수 있는 금액
     * @param allocations 이 수납의 모든 충당과 취소. 기록한 순서다
     */
    record ReceiptState(Receipt receipt, Money available, List<Allocation> allocations) {
    }

    /** @param created 거짓이면 이미 반영된 입금이라 아무것도 바꾸지 않았다 */
    record Deposited(boolean created, ReceiptState state) {
    }

    @Override
    public ReceiptId settleConfirmedPayment(OperationContext context, NewReceipt receipt, ReceivableId target) {
        return receive(context, receipt, List.of(target), PAYMENT_REASON).id();
    }

    /**
     * 확인된 입금을 수납하고 담당자가 정한 채권에 순서대로 남은 잔액까지 충당한다. 그 사이 채권이 줄었어도 받은 돈은
     * 거부하지 않고, 충당하지 못한 만큼 미충당으로 남긴다(R03-07).
     */
    @TlaAction({"R03.Deposit", "R04.Deposit"})
    Deposited deposit(NewReceipt receipt, List<ReceivableId> targets, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        requireReason(reason);
        requireTargets(targets);
        if (receipt.method() == NewReceipt.Method.CARD) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "카드 결제는 직접 등록할 수 없다");
        }
        if (receipt.customerId() == null || receipt.receivedAt() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "충당할 입금에는 고객과 입금일이 있어야 한다");
        }
        record Request(NewReceipt receipt, List<ReceivableId> targets) {
        }
        var command = new OperationCommand(OperationType.RECORD_RECEIPT, requestKey, new Request(receipt, targets), actor,
                receipt.customerId(), BusinessTime.dateOf(receipt.receivedAt()), reason);
        return operations.execute(command, Deposited.class, context -> {
            var recorded = receive(context, receipt, targets, reason);
            return new Deposited(recorded.created(), state(recorded.id()));
        });
    }

    /** 확인된 수납을 담당자가 정한 금액 그대로 충당한다. 하나라도 한도를 넘으면 모두 충당하지 않는다. */
    @TlaAction({"R05.Allocate", "R07.Allocate"})
    ReceiptState allocate(ReceiptId id, List<Line> lines, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        requireReason(reason);
        requireTargets(lines.stream().map(Line::receivableId).toList());
        record Request(ReceiptId receiptId, List<Line> lines) {
        }
        var command = new OperationCommand(OperationType.ALLOCATE, requestKey, new Request(id, lines), actor,
                ownerOf(id), null, reason);
        return operations.execute(command, ReceiptState.class, context -> {
            for (Line line : lines) {
                apply(context, id, owned(context, line.receivableId()), line.amount(), reason);
            }
            return state(id);
        });
    }

    /**
     * 충당을 취소해 미충당으로 돌린다. 원래 충당은 그대로 두고 취소를 따로 기록한다(R05-07).
     *
     * @param amount {@code null}이면 남은 금액 전부
     */
    @TlaAction({"R05.Cancel", "R07.Unallocate"})
    ReceiptState reverse(AllocationId id, Money amount, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        requireReason(reason);
        ReceiptId receiptId = receipts.allocation(id).receiptId();
        record Request(AllocationId allocationId, Money amount) {
        }
        var command = new OperationCommand(OperationType.REVERSE_ALLOCATION, requestKey, new Request(id, amount), actor,
                ownerOf(receiptId), null, reason);
        return operations.execute(command, ReceiptState.class, context -> {
            Allocation original = receipts.allocation(id);
            Money cancelled = amount == null ? original.effective() : amount;
            if (amount == null && original.reverses() == null && cancelled.zero()) {
                throw new BusinessException(ErrorCode.BALANCE_CHANGED, "이미 모두 취소한 충당이다");
            }
            reverseAllocation(context, id, cancelled, reason);
            return state(receiptId);
        });
    }

    @Override
    public AllocationId reverseAllocation(OperationContext context, AllocationId id, Money amount, String reason) {
        AllocationId reversal = receiptLedger.reverseAllocation(context, id, amount, reason);
        receivableLedger.post(context, receipts.allocation(id).receivableId(),
                NewMovement.ofAllocation(MovementKind.UNALLOCATE, amount, reversal));
        return reversal;
    }

    @Override
    public AllocationId allocate(OperationContext context, ReceiptId receiptId, ReceivableId receivableId, Money amount,
            String reason) {
        return apply(context, receiptId, owned(context, receivableId), amount, reason);
    }

    @TlaAction({"R03.Record", "R07.Receive"})
    private ReceiptLedger.Recorded receive(OperationContext context, NewReceipt receipt, List<ReceivableId> targets,
            String reason) {
        if (receipt.customerId() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "고객을 모르는 돈은 충당할 수 없다");
        }
        // 충당할 수 없는 대상이면 수납을 저장하기 전에 거부한다.
        targets.forEach(target -> owned(context, target));
        var recorded = receiptLedger.record(context, receipt);
        if (!recorded.created()) {
            return recorded;
        }
        for (ReceivableId target : targets) {
            Receivable receivable = receivables.get(target);
            Money amount = receipts.get(recorded.id()).available().min(receivable.balance());
            if (amount.positive()) {
                apply(context, recorded.id(), receivable, amount, reason);
            }
        }
        return recorded;
    }

    private AllocationId apply(OperationContext context, ReceiptId id, Receivable receivable, Money amount, String reason) {
        // 두 원장의 귀속일이 같아야 한다. 결제를 늦게 확인했거나 나중에 충당해도 돈이 들어온 날부터 본다(Q50, Q53).
        PostingDates dates = receivableLedger.allocationDates(context, receivable.id(), amount,
                BusinessTime.dateOf(receipts.get(id).receivedAt()));
        AllocationId allocation = receiptLedger.allocate(context, id, receivable.id(), amount, reason, dates);
        receivableLedger.post(context, receivable.id(), NewMovement.allocated(amount, allocation, dates));
        restoreIfCleared(context, receivable.subscriptionId());
        return allocation;
    }

    /** 거래마다 구독 하나에 한 번만 확인한다. */
    private record ArrearsCheck(SubscriptionId id) {
    }

    /** 한 거래의 중간 잔액으로는 판단하지 않는다. */
    @Override
    public void restoreIfCleared(OperationContext context, SubscriptionId id) {
        context.beforeSave(new ArrearsCheck(id), () -> {
            if (receivables.outstandingTotal(id).zero()) {
                subscriptions.restoreAfterArrears(context, id);
            }
        });
    }

    /** 잠근 고객의 채권만 돌려준다. */
    private Receivable owned(OperationContext context, ReceivableId id) {
        Receivable receivable = receivables.get(id);
        if (!receivable.customerId().equals(context.customerId().orElse(null))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "다른 고객의 채권에는 충당할 수 없다: " + id);
        }
        return receivable;
    }

    /** 잠글 고객. 한 번 정하면 바뀌지 않으므로 락을 잡기 전에 읽어도 된다. */
    private CustomerId ownerOf(ReceiptId id) {
        CustomerId owner = receipts.get(id).customerId();
        if (owner == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "고객을 확인하지 않은 수납은 충당할 수 없다");
        }
        return owner;
    }

    private ReceiptState state(ReceiptId id) {
        Receipt receipt = receipts.get(id);
        return new ReceiptState(receipt, receipt.available(), receipts.allocationsOf(id));
    }

    private static void requireTargets(List<ReceivableId> targets) {
        if (targets.isEmpty() || Set.copyOf(targets).size() != targets.size()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "충당할 채권을 하나 이상, 겹치지 않게 정해야 한다");
        }
    }

    static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
    }
}
