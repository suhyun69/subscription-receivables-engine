package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.Set;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.port.PaymentProvider.RefundRequest;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(LedgerScenario.class)
class RefundTest extends RefundFixture {

    @Test
    void 승인을_실행하면_금액만_묶고_결제사에_보내_확정되면_반환한다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = requested(receipt, 3_000);
        assertThat(refund.status()).isEqualTo(RefundStatus.REQUESTED);
        assertReceipt(receipt, 0, 0, 3_000);
        verify(provider, never()).refund(any());

        processor.sendRequested();
        assertThat(now(refund).status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(now(refund).providerTxnId()).isNotNull();
        verify(provider).refund(new RefundRequest(refund.requestKey(), receipts.get(receipt).externalTxnId(), Money.won(3_000)));
        assertReceipt(receipt, 3_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
        assertThat(jdbc.sql("SELECT payload->>'amountMinor' FROM outbox_events WHERE type = 'REFUND_SUCCEEDED'")
                .query(String.class).single()).isEqualTo("3000");
    }

    @Test
    void 충당된_돈과_0원과_다른_결제사의_수납은_환불을_요청할_수_없다() {
        ReceiptId receipt = paid("pg-1", 10_000, scenario.opened(customer, 8_000));
        assertThatThrownBy(() -> request(receipt, 2_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> request(receipt, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
        Mockito.doReturn("other").when(provider).code();
        assertThatThrownBy(() -> request(receipt, 1_000)).satisfies(is(ErrorCode.INVALID_REQUEST))
                .hasMessageContaining("지금 연결된 결제사");
        Mockito.doCallRealMethod().when(provider).code();
        assertThat(request(receipt, 2_000).status()).isEqualTo(ApprovalStatus.PENDING);
    }

    /** R07_bad_noreserve의 순서: 환불을 요청해 둔 돈을 충당하거나 또 환불하려 한다. */
    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_요청한_환불_금액은_보내기_전에도_충당과_다른_환불에_쓰이지_않는다() {
        ReceiptId receipt = unallocated(10_000);
        ReceivableId target = scenario.opened(customer, 10_000);
        requested(receipt, 7_000);
        assertThatThrownBy(() -> allocate(receipt, target, 3_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> request(receipt, 3_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        allocate(receipt, target, 3_000);
        assertReceipt(receipt, 0, 3_000, 7_000);
    }

    /** R07_bad_unknownasfail의 순서: 응답이 없는 환불을 실패로 보고 풀면 그 돈이 다시 쓰인다. */
    @ParameterizedTest
    @EnumSource(value = Behavior.class, names = {"APPROVE_THEN_LOSE_RESPONSE", "DECLINE_THEN_LOSE_RESPONSE", "KEEP_PROCESSING"})
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_결과를_모르면_오래_지나도_묶어_두고_확인된_결과대로만_바꾼다(Behavior behavior) {
        ReceiptId receipt = unallocated(10_000);
        ReceivableId target = scenario.opened(customer, 10_000);
        Refund refund = sent(receipt, 10_000, behavior);
        assertThat(refund.status()).isEqualTo(RefundStatus.UNKNOWN);
        clock.advance(Duration.ofDays(30));
        assertThatThrownBy(() -> allocate(receipt, target, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> request(receipt, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertReceipt(receipt, 0, 0, 10_000);

        processor.checkUnresolved();
        switch (behavior) {
            case APPROVE_THEN_LOSE_RESPONSE -> assertReceipt(receipt, 10_000, 0, 0);
            case DECLINE_THEN_LOSE_RESPONSE -> {
                assertThat(now(refund).status()).isEqualTo(RefundStatus.FAILED);
                assertReceipt(receipt, 0, 0, 0);
                allocate(receipt, target, 10_000);
            }
            default -> {
                assertThat(now(refund).status()).isEqualTo(RefundStatus.UNKNOWN);
                assertReceipt(receipt, 0, 0, 10_000);
                provider.finish("refund:" + refund.requestKey());
                processor.checkUnresolved();
                assertReceipt(receipt, 10_000, 0, 0);
            }
        }
        verify(provider, times(1)).refund(any());
    }

    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_확정_실패면_묶은_금액을_풀고_다시_요청할_수_있다() {
        ReceiptId receipt = unallocated(10_000);
        Refund failed = sent(receipt, 10_000, Behavior.DECLINE_TRANSIENT);
        assertThat(failed.status()).isEqualTo(RefundStatus.FAILED);
        assertThat(failed.failureReason()).contains("일시적 장애");
        assertReceipt(receipt, 0, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_FAILED");
        processor.sendRequested();
        processor.checkUnresolved();
        verify(provider, times(1)).refund(any());
        assertThat(sent(receipt, 10_000, Behavior.APPROVE).status()).isEqualTo(RefundStatus.SUCCEEDED);
    }

    @Test
    void 결제사가_받지_못했으면_같은_요청_번호로_다시_보낸다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = sent(receipt, 4_000, Behavior.LOSE_REQUEST);
        assertThat(refund.status()).isEqualTo(RefundStatus.UNKNOWN);
        provider.willRespond(Behavior.LOSE_REQUEST);
        processor.checkUnresolved();
        assertThat(now(refund).status()).isEqualTo(RefundStatus.UNKNOWN);
        processor.checkUnresolved();
        assertThat(now(refund).status()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(provider, times(3)).refund(new RefundRequest(refund.requestKey(), receipts.get(receipt).externalTxnId(),
                Money.won(4_000)));
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertReceipt(receipt, 4_000, 0, 0);
    }

    @ParameterizedTest
    @EnumSource(Crash.class)
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_보내기_직전이나_직후에_죽어도_금액을_묶어_두고_한_번만_환불한다(Crash crash) {
        ReceiptId receipt = unallocated(10_000);
        Refund claimed = processor.claim(requested(receipt, 10_000));
        if (crash == Crash.AFTER_SEND) {
            provider.refund(new RefundRequest(claimed.requestKey(), receipts.get(receipt).externalTxnId(), claimed.amount()));
        }
        // 다시 시작한 프로세스는 아직 응답을 기다리는 중일 수 있는 환불을 건드리지 않는다.
        processor.sendRequested();
        processor.checkUnresolved();
        assertThat(now(claimed).status()).isEqualTo(RefundStatus.DISPATCHING);
        assertReceipt(receipt, 0, 0, 10_000);

        clock.advance(RefundProcessor.RESPONSE_LIMIT);
        processor.checkUnresolved();
        assertThat(now(claimed).status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertReceipt(receipt, 10_000, 0, 0);
    }

    enum Crash { BEFORE_SEND, AFTER_SEND }

    @Test
    void 외부_요청이_멈춰_있으면_보내지_않지만_이미_보낸_환불의_결과는_반영한다() {
        ReceiptId receipt = unallocated(10_000);
        Refund lost = sent(receipt, 1_000, Behavior.LOSE_REQUEST);
        Refund approved = sent(receipt, 2_000, Behavior.APPROVE_THEN_LOSE_RESPONSE);
        Refund waiting = requested(receipt, 3_000);
        // 백업에서 복원해 설정의 복구 번호와 DB의 번호가 다르다.
        gateEpoch(-1);
        processor.sendRequested();
        processor.checkUnresolved();
        assertThatThrownBy(() -> processor.claim(waiting)).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        verify(provider, times(2)).refund(any());
        assertThat(now(waiting).status()).isEqualTo(RefundStatus.REQUESTED);
        assertThat(now(lost).status()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(now(approved).status()).isEqualTo(RefundStatus.SUCCEEDED);

        gateEpoch(0);
        processor.sendRequested();
        processor.checkUnresolved();
        assertReceipt(receipt, 6_000, 0, 0);
    }

    private void gateEpoch(long epoch) {
        jdbc.sql("UPDATE external_request_gate SET recovery_epoch = ?").param(epoch).update();
    }

    @Test
    void 웹훅은_내용을_믿지_않고_다시_조회해_반영하고_여러_번_와도_한_번만_바꾼다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = sent(receipt, 10_000, Behavior.KEEP_PROCESSING);
        assertThatThrownBy(() -> refundResult(refund.requestKey())).satisfies(is(ErrorCode.RESULT_PENDING));
        assertReceipt(receipt, 0, 0, 10_000);
        provider.finish("refund:" + refund.requestKey());
        assertThat(refundResult(refund.requestKey())).isEqualTo(Outcome.PROCESSED);
        assertThat(refundResult(refund.requestKey())).isEqualTo(Outcome.PROCESSED);
        assertReceipt(receipt, 10_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
        assertThat(refundResult("없는 요청")).isEqualTo(Outcome.NEEDS_REVIEW);
    }

    /** R07_bad_lateforce의 순서: 실패로 풀린 돈을 이미 썼는데 환불이 뒤늦게 성공한다. */
    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_실패로_확정한_환불이_나중에_성공하면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다() {
        ReceiptId kept = unallocated(10_000);
        Refund first = sent(kept, 10_000, Behavior.DECLINE_TRANSIENT);
        provider.finish("refund:" + first.requestKey());
        refundResult(first.requestKey());
        refundResult(first.requestKey());
        assertThat(now(first).status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertReceipt(kept, 10_000, 0, 0);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.TIMING_DIFFERENCE)), eq("Refund"),
                eq(first.id().value()), any(), any());

        ReceiptId used = unallocated(10_000);
        Refund second = sent(used, 10_000, Behavior.DECLINE_TRANSIENT);
        allocate(used, scenario.opened(customer, 1), 1);
        provider.finish("refund:" + second.requestKey());
        refundResult(second.requestKey());
        refundResult(second.requestKey());
        assertThat(now(second).status()).isEqualTo(RefundStatus.FAILED);
        assertReceipt(used, 0, 1, 0);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.MISSING)), eq("Refund"),
                eq(second.id().value()), eq(Money.won(10_000)), any());
    }

    @Test
    void 요청과_다른_금액으로_환불됐으면_묶어_둔_채_차이_건을_하나만_남긴다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = sent(receipt, 10_000, Behavior.KEEP_PROCESSING);
        Mockito.doReturn(new Result.Succeeded("txn-x", Money.won(9_000), clock.instant())).when(provider)
                .findRefund(refund.requestKey());
        processor.checkUnresolved();
        processor.checkUnresolved();
        assertThat(now(refund).status()).isEqualTo(RefundStatus.UNKNOWN);
        assertReceipt(receipt, 0, 0, 10_000);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.AMOUNT_MISMATCH)), eq("Refund"),
                eq(refund.id().value()), eq(Money.won(-1_000)), any());
    }
}
