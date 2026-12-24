package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.Approvals;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

/** 실제 승인, 수납, 충당, 채권 원장과 가짜 결제사 위에서 환불한다. */
abstract class RefundFixture {

    static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);
    static final Actor LEE = new Actor("lee", Set.of(Role.APPROVER), null);
    static final Instant PAID_AT = Instant.parse("2026-03-02T00:30:00Z");

    final CustomerId customer = CustomerId.newId();

    @Autowired
    RefundProcessor processor;
    @Autowired
    RefundStore refunds;
    @Autowired
    ReturnMessages messages;
    @Autowired
    Approvals approvals;
    @Autowired
    Operations operations;
    @Autowired
    Settlement settlement;
    @Autowired
    ReceiptQueries receipts;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    TestData data;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;
    @MockitoSpyBean
    FakePaymentProvider provider;
    @MockitoSpyBean
    CollectionSchedule collection;
    @MockitoSpyBean
    ReconciliationCases cases;

    /** 카드로 받은 돈을 그 채권의 잔액까지 충당한다. */
    ReceiptId paid(String txnId, long amount, ReceivableId target) {
        var receipt = new NewReceipt(customer, NewReceipt.Method.CARD, provider.code(), provider.merchantId(), txnId, null,
                "proof", PAID_AT, Money.won(amount));
        return operations.execute(new OperationCommand(OperationType.RESOLVE_PAYMENT, key(), txnId, Actor.system("payment"),
                customer, null, null), ReceiptId.class, context -> settlement.settleConfirmedPayment(context, receipt, target));
    }

    /** 계좌로 받은 돈을 그 채권의 잔액까지 충당한다. */
    ReceiptId deposited(String txnId, long amount, ReceivableId target) {
        var receipt = bank(customer, txnId, amount);
        return operations.execute(new OperationCommand(OperationType.RECORD_RECEIPT, key(), receipt, KIM, customer, null,
                "입금 확인"), ReceiptId.class, context -> settlement.settleConfirmedPayment(context, receipt, target));
    }

    static NewReceipt bank(CustomerId owner, String txnId, long amount) {
        return new NewReceipt(owner, NewReceipt.Method.BANK_TRANSFER, "bank", "account-1", txnId, null, "proof", PAID_AT,
                Money.won(amount));
    }

    /** 전부 미충당으로 남은 계좌입금. */
    ReceiptId unallocatedDeposit(long amount) {
        return deposited("bank-" + key(), amount, scenario.opened(customer, 0));
    }

    /** 전부 미충당으로 남은 카드 수납. */
    ReceiptId unallocated(long amount) {
        return paid("pg-" + key(), amount, scenario.opened(customer, 0));
    }

    AllocationId allocate(ReceiptId receipt, ReceivableId target, long amount) {
        return operations.execute(new OperationCommand(OperationType.ALLOCATE, key(), "충당", KIM, customer, null, "충당"),
                AllocationId.class, context -> settlement.allocate(context, receipt, target, Money.won(amount), "충당"));
    }

    Approval request(ReceiptId receipt, long amount) {
        return approvals.request(ApprovalType.REFUND, customer, receipt.value(),
                new RefundAction.Proposal(receipt, Money.won(amount)), "고객 요청", key(), KIM);
    }

    Approval approved(ReceiptId receipt, long amount) {
        return approvals.approve(request(receipt, amount).id(), "확인", key(), LEE);
    }

    Approval requestReversal(ReceiptId receipt) {
        return approvals.request(ApprovalType.REVERSE_RECEIPT, customer, receipt.value(),
                new ReverseReceiptAction.Proposal(receipt), "잘못 등록", key(), KIM);
    }

    Approval approvedReversal(ReceiptId receipt) {
        return approvals.approve(requestReversal(receipt).id(), "확인", key(), LEE);
    }

    /** 승인받아 수납을 취소한다. */
    void reversed(ReceiptId receipt) {
        assertThat(execute(approvedReversal(receipt))).isEqualTo(ApprovalStatus.EXECUTED);
    }

    ApprovalStatus execute(Approval approval) {
        return approvals.execute(approval.id(), key(), KIM).status();
    }

    /** 승인받아 금액을 묶었고 아직 보내지 않은 환불. */
    Refund requested(ReceiptId receipt, long amount) {
        Approval approval = approved(receipt, amount);
        assertThat(execute(approval)).isEqualTo(ApprovalStatus.EXECUTED);
        return refunds.findByReceipt(receipt).stream().filter(refund -> refund.approvalId().equals(approval.id()))
                .findFirst().orElseThrow();
    }

    /** 결제사가 이렇게 반응하도록 하고 보낸 환불. */
    Refund sent(ReceiptId receipt, long amount, FakePaymentProvider.Behavior behavior) {
        Refund refund = requested(receipt, amount);
        provider.willRespond(behavior);
        processor.sendRequested();
        return now(refund);
    }

    Refund now(Refund refund) {
        return refunds.get(refund.id());
    }

    Outcome forced(String type, String originalTxnId, String txnId, long amount) {
        return receive(Map.of("type", type, "originalTxnId", originalTxnId, "txnId", txnId, "amountMinor", amount,
                "occurredAt", "2026-03-02T00:45:00Z"));
    }

    Outcome chargeback(String originalTxnId, String txnId, long amount) {
        return forced("CHARGEBACK", originalTxnId, txnId, amount);
    }

    Outcome refundResult(String requestKey) {
        return receive(Map.of("type", "REFUND", "requestKey", requestKey));
    }

    Outcome receive(Map<String, Object> payload) {
        var message = message(provider.code(), payload);
        assertThat(messages.supports(message)).isTrue();
        return messages.handle(message);
    }

    InboxMessage message(String source, Map<String, Object> payload) {
        return new InboxMessage(source, key(), json.valueToTree(payload), PAID_AT);
    }

    /** 수납의 금액이 이와 같고 변동 기록의 합과도 맞는다. */
    void assertReceipt(ReceiptId id, long returned, long allocated, long reserved) {
        var receipt = receipts.get(id);
        assertThat(receipt.observedState())
                .isEqualTo("G=" + receipt.gross().amount() + ",R=" + returned + ",A=" + allocated + ",H=" + reserved);
        assertThat(jdbc.sql("SELECT sum(amount)::bigint FROM receipt_movements WHERE receipt_id = ?").param(id.value())
                .query(Long.class).single()).isEqualTo(receipt.available().amount());
        assertThat(jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM allocations WHERE receipt_id = ?").param(id.value())
                .query(Long.class).single()).isEqualTo(allocated);
        assertThat(jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM receipt_returns WHERE receipt_id = ?")
                .param(id.value()).query(Long.class).single()).isEqualTo(returned);
    }

    void assertReceivable(ReceivableId id, long principal, long allocated) {
        assertThat(receivables.get(id).observedState()).isEqualTo("P=" + principal + ",A=" + allocated + ",W=0");
    }

    List<String> events(String prefix) {
        return jdbc.sql("SELECT type FROM outbox_events WHERE type LIKE ? ORDER BY position").param(prefix + "%")
                .query(String.class).list();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
