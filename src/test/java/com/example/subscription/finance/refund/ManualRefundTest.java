package com.example.subscription.finance.refund;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 결제사를 거치지 않은 수납을 담당자가 직접 송금해 환불한다(Q43). */
@IntegrationTest
@Import(LedgerScenario.class)
class ManualRefundTest extends RefundFixture {

    private static final Instant SENT_AT = Instant.parse("2026-03-02T00:50:00Z");

    @Autowired
    ManualRefunds manual;

    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_송금_환불은_결과를_등록하기_전까지_금액을_묶어_두고_자동으로_보내거나_확인하지_않는다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        ReceivableId target = scenario.opened(customer, 10_000);
        Refund refund = requested(receipt, 7_000);
        assertThat(refund.manual()).isTrue();

        clock.advance(Duration.ofDays(30));
        processor.sendRequested();
        processor.checkUnresolved();
        verify(provider, never()).refund(any());
        verify(provider, never()).findRefund(any());
        assertThat(now(refund).status()).isEqualTo(RefundStatus.REQUESTED);
        assertThatThrownBy(() -> allocate(receipt, target, 3_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> request(receipt, 3_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertReceipt(receipt, 0, 0, 7_000);
        assertThat(events("REFUND")).isEmpty();

        Refund done = transferred(refund, "t-1");
        assertThat(done.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(done.providerTxnId()).isEqualTo("t-1");
        assertThat(done.proofRef()).isEqualTo("slip");
        assertReceipt(receipt, 7_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
        // 등록한 날이 아니라 송금한 날에 나간 돈이다.
        assertThat(jdbc.sql("SELECT occurred_on::text FROM receipt_movements WHERE kind = 'RETURN'").query(String.class).single())
                .isEqualTo("2026-03-02");
    }

    @Test
    @TlaInvariant("R07.R07_04_ReturnedNotAllocated")
    void R07_04_같은_송금_거래번호를_다시_등록해도_한_번만_반영하고_다른_환불에는_쓸_수_없다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        Refund refund = requested(receipt, 3_000);
        Refund other = requested(receipt, 3_000);
        transferred(refund, "t-1");
        assertThat(transferred(refund, "t-1").status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertReceipt(receipt, 3_000, 0, 3_000);
        assertThatThrownBy(() -> transferred(other, "t-1")).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(now(other).status()).isEqualTo(RefundStatus.REQUESTED);
        assertReceipt(receipt, 3_000, 0, 3_000);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
        assertThatThrownBy(() -> manual.failed(refund.id(), "계좌 오류", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_송금하지_못했다고_등록하면_묶은_금액이_풀리고_다시_요청할_수_있다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        Refund refund = requested(receipt, 10_000);
        assertThatThrownBy(() -> manual.failed(refund.id(), " ", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        Refund failed = manual.failed(refund.id(), "계좌 오류", key(), KIM);
        assertThat(failed.status()).isEqualTo(RefundStatus.FAILED);
        assertThat(failed.failureReason()).isEqualTo("계좌 오류");
        assertReceipt(receipt, 0, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_FAILED");
        assertThatThrownBy(() -> manual.failed(refund.id(), "계좌 오류", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(requested(receipt, 10_000).status()).isEqualTo(RefundStatus.REQUESTED);
    }

    /** R07_bad_lateforce의 순서를 송금 환불로 옮긴 것이다(Q51). */
    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_실패로_등록한_송금이_실제로_나갔으면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다() {
        ReceiptId kept = unallocatedDeposit(10_000);
        Refund first = requested(kept, 10_000);
        manual.failed(first.id(), "계좌 오류", key(), KIM);
        assertThat(transferred(first, "t-1").status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertReceipt(kept, 10_000, 0, 0);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.TIMING_DIFFERENCE)), eq("Refund"),
                eq(first.id().value()), any(), any());

        ReceiptId used = unallocatedDeposit(10_000);
        Refund second = requested(used, 10_000);
        manual.failed(second.id(), "계좌 오류", key(), KIM);
        allocate(used, scenario.opened(customer, 1), 1);
        assertThat(transferred(second, "t-2").status()).isEqualTo(RefundStatus.FAILED);
        assertReceipt(used, 0, 1, 0);
        verify(cases, times(1)).open(any(), eq(Set.of(DifferenceCategory.MISSING)), eq("Refund"),
                eq(second.id().value()), eq(Money.won(10_000)), any());
    }

    @Test
    void 결제사로_보내는_환불과_받기_전에_보냈다는_송금과_다른_역할은_결과를_등록할_수_없다() {
        Refund card = requested(unallocated(10_000), 1_000);
        assertThatThrownBy(() -> transferred(card, "t-1")).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> manual.failed(card.id(), "오류", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));

        Refund refund = requested(unallocatedDeposit(10_000), 1_000);
        assertThatThrownBy(() -> manual.transferred(refund.id(), "t-1", "slip", PAID_AT.minusSeconds(1), key(), KIM))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        for (Role role : List.of(Role.APPROVER, Role.COLLECTION_OPERATOR, Role.SUPPORT_READONLY)) {
            var actor = new Actor("park", Set.of(role), null);
            assertThatThrownBy(() -> manual.transferred(refund.id(), "t-1", "slip", SENT_AT, key(), actor))
                    .satisfies(is(ErrorCode.FORBIDDEN));
            assertThatThrownBy(() -> manual.failed(refund.id(), "오류", key(), actor)).satisfies(is(ErrorCode.FORBIDDEN));
        }
        assertThat(now(refund).status()).isEqualTo(RefundStatus.REQUESTED);
    }

    @Test
    void 복원한_뒤_대조하기_전에는_송금_환불을_실행하지_않지만_이미_보낸_결과는_등록한다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        Refund sent = requested(receipt, 1_000);
        Approval waiting = approved(receipt, 2_000);
        jdbc.sql("UPDATE external_request_gate SET recovery_epoch = -1").update();
        assertThatThrownBy(() -> execute(waiting)).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        assertReceipt(receipt, 0, 0, 1_000);
        transferred(sent, "t-1");
        assertReceipt(receipt, 1_000, 0, 0);
        jdbc.sql("UPDATE external_request_gate SET recovery_epoch = 0").update();
        // 결과를 등록하면서 수납의 금액이 바뀌었으므로 앞의 승인은 쓸 수 없다.
        assertThat(execute(waiting)).isEqualTo(ApprovalStatus.STALE);
        requested(receipt, 2_000);
        assertReceipt(receipt, 1_000, 0, 2_000);
    }

    private Refund transferred(Refund refund, String txnId) {
        return manual.transferred(refund.id(), txnId, "slip", SENT_AT, key(), KIM);
    }
}
