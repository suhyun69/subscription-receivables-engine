package com.example.subscription.collections.application;

import java.util.List;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.stereotype.Service;

/** 담당자가 확인한 입금을 등록하고 입금자를 정한다. 카드 결제는 결제 결과를 확인한 거래가 수납한다. */
@Service
public class ReceiptRegistration {

    private static final int PAGE_SIZE = 100;

    private final Operations operations;
    private final ReceiptLedger ledger;
    private final ReceiptRepository receipts;

    ReceiptRegistration(Operations operations, ReceiptLedger ledger, ReceiptRepository receipts) {
        this.operations = operations;
        this.ledger = ledger;
        this.receipts = receipts;
    }

    /**
     * 화면에 보이는 수납(R05-02).
     *
     * @param customerIdentified 거짓이면 입금자를 모른다
     * @param cancelled          잘못 등록해 취소했는가(Q44)
     * @param replaces           취소한 입금을 다시 등록한 것이면 그 취소된 수납, 아니면 {@code null}
     */
    public record Details(Receipt receipt, boolean customerIdentified, String proofRef, Money unallocated, Money available,
            boolean cancelled, ReceiptId replaces) {
    }

    /** 같은 외부 거래를 다시 등록하면 새로 저장하지 않고 그 수납을 돌려준다. */
    public ReceiptLedger.Recorded register(NewReceipt receipt, String reason, String requestKey, Actor actor) {
        requireRegistrable(receipt, actor);
        return register(receipt, receipt, reason, requestKey, actor, context -> ledger.record(context, receipt));
    }

    /** 취소한 입금을 그 수납을 지정해 같은 거래번호로 다시 등록한다(Q45). 금액, 고객, 입금일은 바로잡아 적을 수 있다. */
    public ReceiptLedger.Recorded registerAgain(ReceiptId cancelled, NewReceipt receipt, String reason, String requestKey,
            Actor actor) {
        requireRegistrable(receipt, actor);
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        record Request(ReceiptId cancelled, NewReceipt receipt) {
        }
        return register(receipt, new Request(cancelled, receipt), reason, requestKey, actor,
                context -> ledger.recordAgain(context, receipt, cancelled));
    }

    private static void requireRegistrable(NewReceipt receipt, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        if (receipt.method() == NewReceipt.Method.CARD) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "카드 결제는 직접 등록할 수 없다");
        }
        if (receipt.receivedAt() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "입금일을 적어야 한다");
        }
    }

    private ReceiptLedger.Recorded register(NewReceipt receipt, Object content, String reason, String requestKey, Actor actor,
            OperationWork<ReceiptLedger.Recorded> work) {
        var command = new OperationCommand(OperationType.RECORD_RECEIPT, requestKey, content, actor, receipt.customerId(),
                BusinessTime.dateOf(receipt.receivedAt()), reason);
        return operations.execute(command, ReceiptLedger.Recorded.class, work);
    }

    /** 입금자를 정한다. 근거를 사유에 적는다. */
    public ReceiptId identify(ReceiptId id, CustomerId customerId, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        var command = new OperationCommand(OperationType.IDENTIFY_RECEIPT, requestKey, id, actor, customerId, null, reason);
        return operations.execute(command, ReceiptId.class, context -> {
            ledger.identify(context, id, customerId);
            return id;
        });
    }

    public Details details(ReceiptId id, Actor actor) {
        requireReader(actor);
        return details(receipts.get(id));
    }

    public List<Details> findByCustomer(CustomerId customerId, Actor actor) {
        requireReader(actor);
        return receipts.findByCustomer(customerId).stream().map(this::details).toList();
    }

    /** 입금자를 확인해야 하는 수납. 오래된 것부터다. */
    public List<Details> findUnidentified(Actor actor) {
        requireReader(actor);
        return receipts.findUnidentified(PAGE_SIZE).stream().map(this::details).toList();
    }

    private Details details(Receipt receipt) {
        return new Details(receipt, receipt.customerId() != null, receipts.proofRef(receipt.id()), receipt.unallocated(),
                receipt.available(), receipts.cancelled(receipt.id()), receipts.replaces(receipt.id()).orElse(null));
    }

    private static void requireReader(Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR);
    }
}
