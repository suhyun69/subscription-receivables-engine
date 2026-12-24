package com.example.subscription.collections.application;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.example.subscription.collections.application.ReceiptRepository.MovementKind;
import com.example.subscription.collections.application.ReceiptRepository.MovementSource;
import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries.ConfirmedReturn;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.PostingDates;
import org.springframework.stereotype.Service;

/**
 * {@link ReceiptLedger}의 구현. 모든 금액 판단은 수납을 잠근 뒤에 읽은 값으로 한다.
 * 변경 이력과 이벤트도 여기서 남기므로 부르는 쪽이 같은 내용을 다시 남기지 않는다.
 */
@Service
class ReceiptLedgerService implements ReceiptLedger {

    private final ReceiptRepository receipts;

    ReceiptLedgerService(ReceiptRepository receipts) {
        this.receipts = receipts;
    }

    /** 변경 이력에 남기는 수납의 상태. 입금자 이름은 넣지 않는다. */
    private record State(CustomerId customerId, Money gross, Money returned, Money allocated, Money reserved) {

        static State of(Receipt receipt) {
            return new State(receipt.customerId(), receipt.gross(), receipt.returned(), receipt.allocated(), receipt.reserved());
        }
    }

    @Override
    @TlaAction("R05.RecordReceipt")
    public Recorded record(OperationContext context, NewReceipt receipt) {
        requireEvidence(receipt);
        if (receipt.customerId() != null) {
            context.requireCustomer(receipt.customerId());
        }
        var id = ReceiptId.newId();
        if (!receipts.insert(context, id, receipt)) {
            // 취소된 수납이어도 되살리지 않고 돌려준다. 다시 등록하려면 그 수납을 지정해야 한다(Q45).
            return repeated(context, receipts.registrations(receipt), receipt);
        }
        return recorded(context, id);
    }

    @Override
    @TlaAction("R03.Reregister")
    public Recorded recordAgain(OperationContext context, NewReceipt receipt, ReceiptId cancelled) {
        requireEvidence(receipt);
        if (receipt.customerId() != null) {
            context.requireCustomer(receipt.customerId());
        }
        // 고객을 다르게 등록했던 입금일 수 있어 고객 락으로는 막지 못한다. 취소된 수납을 잠가 동시 재등록을 줄 세운다.
        Receipt original = receipts.lock(cancelled);
        if (!receipts.cancelled(cancelled)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "취소된 수납만 다시 등록할 수 있다");
        }
        if (!original.source().equals(receipt.source()) || !original.sourceAccount().equals(receipt.sourceAccount())
                || !original.externalTxnId().equals(receipt.externalTxnId())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "취소된 수납과 거래번호가 같아야 한다");
        }
        var already = receipts.replacementOf(cancelled);
        if (already.isPresent()) {
            return repeated(context, List.of(already.get()), receipt);
        }
        var id = ReceiptId.newId();
        receipts.insertReplacement(context, id, receipt, cancelled);
        return recorded(context, id);
    }

    /** 저장된 것 중 내용이 같은 가장 최근 수납을 돌려준다. 다른 내용뿐이면 거부한다. */
    private Recorded repeated(OperationContext context, List<Receipt> stored, NewReceipt receipt) {
        Receipt existing = stored.stream().filter(candidate -> sameContent(candidate, receipt)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_STATE, "같은 외부 거래가 다른 금액이나 고객으로 저장돼 있다"));
        // 이력이 없는 거래는 저장되지 않는다. 반복해서 받은 사실만 남기고 금액은 그대로 둔다.
        audit(context, "RECEIPT_REPEATED", existing, existing);
        return new Recorded(existing.id(), false);
    }

    private Recorded recorded(OperationContext context, ReceiptId id) {
        Receipt created = receipts.get(id);
        receipts.appendMovement(context, created, created.gross(), MovementKind.RECEIVE, MovementSource.NONE,
                PostingDates.of(context));
        context.audit(new AuditEntry("RECEIPT_RECORDED", "Receipt", id.value(), null, State.of(created), context.occurredOn()));
        context.publish(new DomainEvent(EventType.RECEIPT_RECORDED, id.value(), Map.of(
                "amountMinor", created.gross().amount(), "currency", "KRW", "method", created.method().name(),
                "customerIdentified", created.customerId() != null)));
        return new Recorded(id, true);
    }

    @Override
    @TlaAction("R05.Identify")
    public void identify(OperationContext context, ReceiptId id, CustomerId customerId) {
        context.requireCustomer(customerId);
        Receipt before = receipts.lock(id);
        if (before.customerId() != null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 고객이 정해진 수납이다");
        }
        receipts.setCustomer(id, customerId);
        audit(context, "RECEIPT_IDENTIFIED", before, receipts.get(id));
    }

    @Override
    public AllocationId allocate(OperationContext context, ReceiptId id, ReceivableId receivableId, Money amount, String reason,
            PostingDates dates) {
        requirePositive(amount);
        requireReason(reason);
        Receipt before = lockIdentified(context, id);
        requireAvailable(before, amount);
        return save(context, before, receivableId, amount, null, reason, dates);
    }

    @Override
    public AllocationId reverseAllocation(OperationContext context, AllocationId id, Money amount, String reason) {
        requirePositive(amount);
        requireReason(reason);
        Receipt before = lockIdentified(context, receipts.allocation(id).receiptId());
        // 잠그기 전에 다른 취소가 끝났을 수 있으므로 남은 금액은 다시 읽는다.
        Allocation original = receipts.allocation(id);
        if (original.reverses() != null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "충당 취소는 다시 취소할 수 없다");
        }
        if (amount.compareTo(original.effective()) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "취소할 금액이 남은 충당액보다 많다");
        }
        return save(context, before, original.receivableId(), amount.negate(), id, reason, reversalDates(context, id));
    }

    /** 거래한 날이되 원래 충당보다 앞서지 않는다(Q55). 차지백은 충당을 기록한 날보다 먼저 일어났을 수 있다. */
    private PostingDates reversalDates(OperationContext context, AllocationId original) {
        LocalDate allocated = receipts.datesOf(original).postingDate();
        // 거래의 귀속일은 이미 마감 뒤의 열린 날짜이고 충당의 귀속일이 더 늦으면 그날도 열려 있다.
        return new PostingDates(later(context.occurredOn(), allocated), later(context.postingDate(), allocated));
    }

    /**
     * 실제로 일어난 날이되, 그날 충당에 묶여 있던 돈이면 푼 날부터다(Q59). 실제로 일어난 시각은 반환 기록에 남는다.
     * 이 반환을 기록하기 전에 부른다.
     */
    private PostingDates returnDates(OperationContext context, ReceiptId id, Money amount) {
        LocalDate unallocated = receipts.unallocatedSince(id, amount, context.today());
        return new PostingDates(later(context.occurredOn(), unallocated), later(context.postingDate(), unallocated));
    }

    private static LocalDate later(LocalDate one, LocalDate other) {
        return one.isAfter(other) ? one : other;
    }

    /** 충당이나 취소 한 줄을 추가하고 수납의 충당액을 같은 거래에서 고친다. 채권의 충당액은 부르는 쪽이 고친다. */
    @TlaAction("R05.Save")
    private AllocationId save(OperationContext context, Receipt before, ReceivableId receivableId, Money amount,
            AllocationId reverses, String reason, PostingDates dates) {
        var id = AllocationId.newId();
        receipts.insertAllocation(context, id, before, receivableId, amount, reverses, reason, dates);
        Receipt after = with(before, before.returned(), before.allocated().plus(amount), before.reserved());
        receipts.saveBalance(context, before, after, reverses == null ? MovementKind.ALLOCATE : MovementKind.UNALLOCATE,
                new MovementSource(id, null, null), dates);

        Allocation saved = receipts.allocation(id);
        boolean applied = reverses == null;
        context.audit(new AuditEntry(applied ? "ALLOCATION_APPLIED" : "ALLOCATION_REVERSED", "Allocation", id.value(), null,
                saved, dates.postingDate()));
        var payload = new HashMap<String, Object>(Map.of("receiptId", before.id().toString(),
                "receivableId", receivableId.toString(), "amountMinor", amount.amount(), "currency", "KRW"));
        if (!applied) {
            payload.put("reverses", reverses.toString());
        }
        context.publish(new DomainEvent(applied ? EventType.ALLOCATION_APPLIED : EventType.ALLOCATION_REVERSED, id.value(), payload));
        return id;
    }

    @Override
    public void reserveRefund(OperationContext context, ReceiptId id, RefundId refundId, Money amount) {
        requirePositive(amount);
        Receipt before = lockIdentified(context, id);
        if (receipts.reservedFor(id, refundId).positive() || receipts.refundReturned(refundId)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 금액을 묶었거나 끝난 환불이다");
        }
        requireAvailable(before, amount);
        Receipt after = with(before, before.returned(), before.allocated(), before.reserved().plus(amount));
        receipts.saveBalance(context, before, after, MovementKind.REFUND_RESERVED, new MovementSource(null, null, refundId),
                PostingDates.of(context));
        audit(context, "REFUND_RESERVED", before, after);
    }

    @Override
    public void releaseRefund(OperationContext context, ReceiptId id, RefundId refundId, Money amount) {
        requirePositive(amount);
        Receipt before = lockIdentified(context, id);
        requireReserved(id, refundId, amount);
        Receipt after = with(before, before.returned(), before.allocated(), before.reserved().minus(amount));
        receipts.saveBalance(context, before, after, MovementKind.REFUND_RELEASED, new MovementSource(null, null, refundId),
                PostingDates.of(context));
        audit(context, "REFUND_RELEASED", before, after);
    }

    @Override
    public boolean confirmReturn(OperationContext context, ReceiptId id, Return confirmed) {
        requireEvidence(confirmed);
        Receipt before = receipts.lock(id);
        // 입금자를 모르는 수납도 은행이 되돌려 갈 수 있다. 그때는 잠글 고객이 없다.
        if (before.customerId() != null) {
            context.requireCustomer(before.customerId());
        }
        var existing = receipts.findReturn(confirmed.source(), confirmed.externalTxnId());
        if (existing.isPresent()) {
            return repeated(context, before, existing.get(), confirmed);
        }

        Money amount = confirmed.amount();
        Money reserved = before.reserved();
        if (confirmed.kind() == ReturnKind.REFUND) {
            requireReserved(id, confirmed.refundId(), amount);
            reserved = reserved.minus(amount);
        } else {
            requireAvailable(before, amount);
        }
        var returnId = UUID.randomUUID();
        if (!receipts.insertReturn(context, returnId, id, confirmed)) {
            // 다른 수납의 반환으로 방금 저장됐다.
            return repeated(context, before, receipts.findReturn(confirmed.source(), confirmed.externalTxnId()).orElseThrow(), confirmed);
        }
        Receipt after = with(before, before.returned().plus(amount), before.allocated(), reserved);
        receipts.saveBalance(context, before, after, MovementKind.RETURN, new MovementSource(null, returnId, confirmed.refundId()),
                returnDates(context, id, amount));
        audit(context, "RECEIPT_RETURNED", before, after);
        context.publish(new DomainEvent(EventType.RECEIPT_RETURNED, id.value(),
                Map.of("amountMinor", amount.amount(), "currency", "KRW", "kind", confirmed.kind().name())));
        return true;
    }

    @Override
    public void cancel(OperationContext context, ReceiptId id) {
        Receipt before = lockIdentified(context, id);
        if (before.method() == NewReceipt.Method.CARD) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "카드 수납은 취소할 수 없다. 결제사로 환불해야 한다");
        }
        if (before.reserved().positive() || before.returned().positive()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "환불하려고 묶었거나 이미 돌려준 금액이 있는 수납은 취소할 수 없다");
        }
        confirmReturn(context, id, new Return(ReturnKind.CANCELLATION, before.gross(), ReceiptRepository.REVERSAL_SOURCE,
                id.toString(), null, context.recordedAt()));
    }

    private boolean repeated(OperationContext context, Receipt receipt, ConfirmedReturn existing, Return confirmed) {
        if (!existing.receiptId().equals(receipt.id()) || existing.kind() != confirmed.kind()
                || !existing.amount().equals(confirmed.amount()) || !Objects.equals(existing.refundId(), confirmed.refundId())) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "같은 외부 거래가 다른 내용의 반환으로 저장돼 있다");
        }
        audit(context, "RETURN_REPEATED", receipt, receipt);
        return false;
    }

    /** 고객이 정해진 수납만 충당하거나 환불한다(R05-06). */
    private Receipt lockIdentified(OperationContext context, ReceiptId id) {
        Receipt receipt = receipts.lock(id);
        if (receipt.customerId() == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "고객을 확인하지 않은 수납은 쓸 수 없다");
        }
        context.requireCustomer(receipt.customerId());
        return receipt;
    }

    private void requireReserved(ReceiptId id, RefundId refundId, Money amount) {
        if (amount.compareTo(receipts.reservedFor(id, refundId)) > 0) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이 환불로 묶어 둔 금액보다 많다");
        }
    }

    private static void requireAvailable(Receipt receipt, Money amount) {
        if (amount.compareTo(receipt.available()) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "쓸 수 있는 수납금이 모자란다");
        }
    }

    /**
     * 같은 외부 거래를 다시 받으면서 고객을 모른다고 한 것은 다른 내용이 아니다. 은행은 담당자가 확인한 고객을 모른다.
     * 반대로 고객을 모르던 수납에 고객을 적어 보내면 저장된 줄 알 수 있으므로 거부한다. 고객은 {@link #identify}로만 정한다.
     */
    private static boolean sameContent(Receipt existing, NewReceipt receipt) {
        boolean sameCustomer = receipt.customerId() == null || receipt.customerId().equals(existing.customerId());
        return sameCustomer && existing.gross().equals(receipt.amount());
    }

    /** 확인된 거래라는 근거가 있어야 한다(R05-01, R05-02). */
    private static void requireEvidence(NewReceipt receipt) {
        if (receipt.method() == null || receipt.receivedAt() == null || blank(receipt.source()) || blank(receipt.sourceAccount())
                || blank(receipt.externalTxnId()) || blank(receipt.proofRef())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "수납에는 수단, 입금일, 외부 거래 번호, 증빙이 있어야 한다");
        }
    }

    private static void requireEvidence(Return confirmed) {
        requirePositive(confirmed.amount());
        if (confirmed.kind() == null || confirmed.occurredAt() == null || blank(confirmed.source())
                || blank(confirmed.externalTxnId())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "반환에는 종류, 일어난 시각, 외부 거래 번호가 있어야 한다");
        }
        if ((confirmed.kind() == ReturnKind.REFUND) != (confirmed.refundId() != null)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "환불 번호는 환불일 때만 적는다");
        }
    }

    private static void requirePositive(Money amount) {
        if (!amount.positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "금액은 0보다 커야 한다");
        }
    }

    private static void requireReason(String reason) {
        if (blank(reason)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static Receipt with(Receipt receipt, Money returned, Money allocated, Money reserved) {
        return new Receipt(receipt.id(), receipt.customerId(), receipt.method(), receipt.source(), receipt.sourceAccount(),
                receipt.externalTxnId(), receipt.payerName(), receipt.receivedAt(), receipt.gross(), returned, allocated, reserved);
    }

    private static void audit(OperationContext context, String action, Receipt before, Receipt after) {
        context.audit(new AuditEntry(action, "Receipt", after.id().value(), State.of(before), State.of(after), context.occurredOn()));
    }
}
