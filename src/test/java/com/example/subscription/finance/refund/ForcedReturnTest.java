package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.refund.HeldReturns.Resolution;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.integration.inbox.Inbox;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(LedgerScenario.class)
class ForcedReturnTest extends RefundFixture {

    @Autowired
    Inbox inbox;

    /** R07_bad_chargebackkeeps의 순서: 완납된 채권의 돈을 카드사가 되찾아 간다. */
    @ParameterizedTest
    @ValueSource(strings = {"CHARGEBACK", "CANCELLATION"})
    @TlaInvariant("R07.R07_04_ReturnedNotAllocated")
    void R07_04_강제로_반환된_금액은_충당에서_풀려_채권이_되살아나고_자동으로_결제하지_않는다(String type) {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.PAID);

        assertThat(forced(type, "pg-1", "cb-1", 10_000)).isEqualTo(Outcome.PROCESSED);

        assertReceipt(receipt, 10_000, 0, 0);
        assertReceivable(receivable, 10_000, 0);
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.OPEN);
        verify(collection).stop(any(), eq(receivable), any());
        verify(collection, never()).reopen(any(), any(), any(), any(), any());
        assertThat(jdbc.sql("SELECT status FROM subscriptions WHERE id = ?")
                .param(receivables.get(receivable).subscriptionId().value()).query(String.class).single()).isEqualTo("ACTIVE");
        assertThat(jdbc.sql("SELECT kind FROM receipt_returns").query(String.class).single()).isEqualTo(type);
        assertThat(events("RECEIVABLE_REOPENED")).hasSize(1);
    }

    /** R08_bad_cancelbefore의 순서: 충당은 채권이 생긴 날에 들어갔는데 차지백은 그보다 먼저 일어났다. */
    @Test
    @TlaInvariant("R08.R08_05_CancelNotBeforeAllocation")
    void R08_05_차지백이_충당보다_먼저_일어났어도_충당_취소는_원래_충당보다_앞서지_않는다() {
        clock.moveTo(LocalDate.of(2026, 3, 5));
        ReceivableId receivable = scenario.opened(customer, 10_000);
        paid("pg-1", 10_000, receivable);
        clock.moveTo(LocalDate.of(2026, 3, 10));
        chargeback("pg-1", "cb-1", 10_000);

        assertThat(receivables.movements(receivable)).extracting(movement -> movement.postingDate().getDayOfMonth())
                .containsExactly(5, 5, 5);
        assertThat(receivables.balanceAsOf(receivable, LocalDate.of(2026, 3, 4), clock.instant()).zero()).isTrue();
        assertThat(jdbc.sql("SELECT DISTINCT posting_date::text FROM receipt_movements WHERE kind = 'UNALLOCATE'")
                .query(String.class).single()).isEqualTo("2026-03-05");
    }

    /** R08_bad_returnasis의 순서: 충당을 푼 뒤에, 충당돼 있던 때 일어난 차지백이 온다. */
    @Test
    @TlaInvariant("R08.R08_05_PastUnallocatedNeverBelowZero")
    void R08_05_충당에_묶였던_때_일어난_차지백은_푼_날에_귀속하고_실제로_일어난_시각을_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        clock.moveTo(LocalDate.of(2026, 3, 10));
        scenario.run(customer, null, context -> settlement.reverseAllocation(context, receipts.allocationsOf(receipt).getFirst().id(),
                Money.won(10_000), "잘못 충당"));
        clock.moveTo(LocalDate.of(2026, 3, 11));
        chargeback("pg-1", "cb-1", 10_000);

        assertThat(jdbc.sql("SELECT kind || ' ' || posting_date FROM receipt_movements WHERE receipt_id = ? ORDER BY seq")
                .param(receipt.value()).query(String.class).list())
                .containsExactly("RECEIVE 2026-03-02", "ALLOCATE 2026-03-02", "UNALLOCATE 2026-03-10", "RETURN 2026-03-10");
        assertThat(jdbc.sql("SELECT (occurred_at AT TIME ZONE 'Asia/Seoul')::date::text FROM receipt_returns")
                .query(String.class).single()).isEqualTo("2026-03-02");
        assertReceipt(receipt, 10_000, 0, 0);
    }

    @Test
    @TlaInvariant("R07.R07_04_ReturnedNotAllocated")
    void R07_04_미충당에서_먼저_빼고_모자란_만큼만_최근_충당부터_푼다() {
        ReceivableId first = scenario.opened(customer, 4_000);
        ReceivableId second = scenario.opened(customer, 3_000);
        ReceivableId last = scenario.opened(customer, 2_000);
        ReceiptId receipt = paid("pg-1", 10_000, first);
        allocate(receipt, second, 3_000);
        allocate(receipt, last, 2_000);

        chargeback("pg-1", "cb-1", 1_000);
        assertReceipt(receipt, 1_000, 9_000, 0);
        verify(collection, never()).stop(any(), any(), any());

        chargeback("pg-1", "cb-2", 4_000);
        assertReceipt(receipt, 5_000, 5_000, 0);
        assertReceivable(last, 2_000, 0);
        assertReceivable(second, 3_000, 1_000);
        assertReceivable(first, 4_000, 4_000);
        verify(collection).stop(any(), eq(last), any());
        verify(collection).stop(any(), eq(second), any());
        verify(collection, never()).stop(any(), eq(first), any());
    }

    @Test
    void 같은_외부_거래가_다른_메시지로_또_와도_한_번만_반영하고_내용이_다르면_차이_건을_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        for (int i = 0; i < 3; i++) {
            assertThat(chargeback("pg-1", "cb-1", 4_000)).isEqualTo(Outcome.PROCESSED);
        }
        assertReceipt(receipt, 4_000, 6_000, 0);
        verify(cases, never()).open(any(), any(), any(), any(), any(), any());
        chargeback("pg-1", "cb-1", 5_000);
        chargeback("pg-1", "cb-1", 5_000);
        assertReceipt(receipt, 4_000, 6_000, 0);
        assertReceivable(receivable, 10_000, 6_000);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.DUPLICATE)), eq("Receipt"), eq(receipt.value()),
                any(), any());
    }

    @Test
    void 이미_환불로_반영한_거래가_강제_취소로_또_오면_충당을_풀지_않고_차이_건을_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 6_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        Refund refund = sent(receipt, 4_000, Behavior.APPROVE);
        forced("CANCELLATION", "pg-1", refund.providerTxnId(), 4_000);
        assertReceipt(receipt, 4_000, 6_000, 0);
        assertReceivable(receivable, 6_000, 6_000);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.DUPLICATE)), eq("Receipt"), eq(receipt.value()),
                any(), any());
    }

    /** 결과를 모르는 환불의 금액은 차지백에도 쓰지 않는다. */
    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_묶인_환불과_겹쳐_받은_금액을_넘는_차지백은_반영하지_않고_차이_건으로_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 6_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        Refund unknown = sent(receipt, 1_000, Behavior.KEEP_PROCESSING);
        Refund waiting = requested(receipt, 3_000);
        assertThat(chargeback("pg-1", "cb-1", 6_001)).isEqualTo(Outcome.PROCESSED);
        assertThat(chargeback("pg-1", "cb-1", 6_001)).isEqualTo(Outcome.PROCESSED);
        assertReceipt(receipt, 0, 6_000, 4_000);
        assertReceivable(receivable, 6_000, 6_000);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.AMOUNT_MISMATCH)), eq("Receipt"),
                eq(receipt.value()), eq(Money.won(1)), any());

        // 돈이 이미 나갔을 수 있으므로 담당자가 확인하기 전에는 더 보내지 않는다. 보낸 것의 결과는 반영한다.
        processor.sendRequested();
        assertThat(now(waiting).status()).isEqualTo(RefundStatus.REQUESTED);
        assertThat(now(waiting).sendBlocked()).isTrue();
        assertThatThrownBy(() -> processor.claim(now(waiting))).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> request(receipt, 1)).satisfies(is(ErrorCode.INVALID_STATE));
        verify(provider, times(1)).refund(any());
        provider.finish("refund:" + unknown.requestKey());
        processor.checkUnresolved();
        assertReceipt(receipt, 1_000, 6_000, 3_000);
    }

    /** 묶었던 환불이 끝나 돈이 남은 뒤에는 승인받아 반영할 수 있다(Q49). */
    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_반영하지_못한_차지백은_승인받아야_반영되고_쓸_수_있는_금액과_충당액의_합을_넘으면_반영되지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 6_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        Refund refund = sent(receipt, 4_000, Behavior.KEEP_PROCESSING);
        chargeback("pg-1", "cb-1", 6_001);
        assertThatThrownBy(() -> requestResolution(receipt, "cb-1", Resolution.REFLECT)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertReceipt(receipt, 0, 6_000, 4_000);

        Mockito.doReturn(new Result.Declined(FailureClass.TRANSIENT, "거절")).when(provider).findRefund(refund.requestKey());
        processor.checkUnresolved();
        assertReceipt(receipt, 0, 6_000, 0);
        assertThat(refunds.sendBlocked(receipt)).isTrue();
        Approval approval = requestResolution(receipt, "cb-1", Resolution.REFLECT);
        assertThatThrownBy(() -> execute(approval)).satisfies(is(ErrorCode.NOT_APPROVED));
        assertThatThrownBy(() -> approvals.approve(approval.id(), "확인", key(), KIM)).satisfies(is(ErrorCode.FORBIDDEN));
        approvals.approve(approval.id(), "확인", key(), LEE);
        assertThat(execute(approval)).isEqualTo(ApprovalStatus.EXECUTED);

        assertReceipt(receipt, 6_001, 3_999, 0);
        assertReceivable(receivable, 6_000, 3_999);
        verify(collection).stop(any(), eq(receivable), any());
        assertThat(refunds.sendBlocked(receipt)).isFalse();
        assertThatThrownBy(() -> requestResolution(receipt, "cb-1", Resolution.RELEASE)).satisfies(is(ErrorCode.INVALID_STATE));
        // 처리한 뒤에 같은 통지가 또 와도 다시 반영하거나 막지 않는다.
        chargeback("pg-1", "cb-1", 6_001);
        assertReceipt(receipt, 6_001, 3_999, 0);
        assertThat(refunds.sendBlocked(receipt)).isFalse();
    }

    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_차단만_풀면_금액은_그대로이고_처리하지_않은_차지백이_남아_있으면_환불이_계속_막힌다() {
        ReceiptId receipt = unallocated(10_000);
        String original = receipts.get(receipt).externalTxnId();
        chargeback(original, "cb-1", 10_001);
        chargeback(original, "cb-2", 10_002);
        Approval both = approvals.approve(requestResolution(receipt, "cb-1", Resolution.RELEASE).id(), "확인", key(), LEE);
        Approval same = approvals.approve(requestResolution(receipt, "cb-1", Resolution.RELEASE).id(), "확인", key(), LEE);
        assertThat(execute(both)).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(execute(same)).isEqualTo(ApprovalStatus.STALE);
        assertReceipt(receipt, 0, 0, 0);
        assertThatThrownBy(() -> request(receipt, 1)).satisfies(is(ErrorCode.INVALID_STATE));

        execute(approvals.approve(requestResolution(receipt, "cb-2", Resolution.RELEASE).id(), "확인", key(), LEE));
        assertThat(sent(receipt, 10_000, Behavior.APPROVE).status()).isEqualTo(RefundStatus.SUCCEEDED);
    }

    private Approval requestResolution(ReceiptId receipt, String txnId, Resolution resolution) {
        return approvals.request(ApprovalType.RESOLVE_HELD_RETURN, customer, receipt.value(),
                new ResolveHeldReturnAction.Proposal(receipt, txnId, resolution), "결제사 확인", key(), KIM);
    }

    @Test
    void 짝이_되는_수납이_없거나_형식이_틀리면_사람이_본다() {
        ReceiptId receipt = unallocated(10_000);
        String original = receipts.get(receipt).externalTxnId();
        assertThat(chargeback("없는 거래", "cb-1", 1_000)).isEqualTo(Outcome.NEEDS_REVIEW);
        assertThat(chargeback(original, "cb-1", 0)).isEqualTo(Outcome.NEEDS_REVIEW);
        assertThat(chargeback(original, "", 1_000)).isEqualTo(Outcome.NEEDS_REVIEW);
        assertThat(receive(Map.of("type", "CHARGEBACK", "originalTxnId", original, "txnId", "cb-1", "amountMinor", "천원",
                "occurredAt", "2026-03-02T00:45:00Z"))).isEqualTo(Outcome.NEEDS_REVIEW);
        assertThat(receive(Map.of("type", "CHARGEBACK", "originalTxnId", original, "txnId", "cb-1", "amountMinor", 1_000,
                "occurredAt", "어제"))).isEqualTo(Outcome.NEEDS_REVIEW);
        assertReceipt(receipt, 0, 0, 0);
    }

    @Test
    void 이_결제사의_환불과_강제_반환만_맡고_수신함에서_받아_처리한다() {
        for (String type : List.of("REFUND", "CHARGEBACK", "CANCELLATION")) {
            assertThat(messages.supports(message("fake", Map.of("type", type)))).isTrue();
            assertThat(messages.supports(message("bank", Map.of("type", type)))).isFalse();
        }
        assertThat(messages.supports(message("fake", Map.of("type", "PAYMENT")))).isFalse();
        assertThat(messages.supports(message("fake", Map.of()))).isFalse();

        ReceiptId receipt = paid("pg-1", 10_000, scenario.opened(customer, 10_000));
        jdbc.sql("""
                INSERT INTO inbox_events (source, event_id, payload, payload_hash, received_at)
                VALUES ('fake', 'e1', '{"type": "CHARGEBACK", "originalTxnId": "pg-1", "txnId": "cb-1", "amountMinor": 10000,
                        "occurredAt": "2026-03-02T00:45:00Z"}', 'hash', '2026-03-02T00:50:00Z')""").update();
        inbox.processReceived();
        assertThat(jdbc.sql("SELECT status FROM inbox_events").query(String.class).single()).isEqualTo("PROCESSED");
        assertReceipt(receipt, 10_000, 0, 0);
    }
}
