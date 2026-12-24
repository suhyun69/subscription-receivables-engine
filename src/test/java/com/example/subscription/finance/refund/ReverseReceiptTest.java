package com.example.subscription.finance.refund;

import java.time.Duration;
import java.util.Set;

import com.example.subscription.collections.application.ReceiptRegistration;
import com.example.subscription.collections.application.port.ReceiptLedger.Recorded;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 잘못 등록한 입금의 취소(Q44)와 재등록(Q45). */
@IntegrationTest
@Import(LedgerScenario.class)
class ReverseReceiptTest extends RefundFixture {

    private static final Actor COLLECTOR = new Actor("park", Set.of(Role.COLLECTION_OPERATOR), null);

    @Autowired
    ReceiptRegistration registration;
    @Autowired
    ManualRefunds manual;

    /** R07_bad_cancelkeeps의 순서: 수납은 취소됐는데 충당이 남아 채권이 낸 것으로 보인다. */
    @Test
    @TlaInvariant("R07.R07_04_ReturnedNotAllocated")
    void R07_04_수납을_취소하면_충당이_모두_풀려_채권이_되살아나고_원래_기록은_남으며_자동으로_결제하지_않는다() {
        ReceivableId first = scenario.opened(customer, 6_000);
        ReceivableId second = scenario.opened(customer, 5_000);
        ReceiptId receipt = deposited("txn", 10_000, first);
        allocate(receipt, second, 3_000);
        var before = receipts.allocationsOf(receipt);

        reversed(receipt);

        assertReceipt(receipt, 10_000, 0, 0);
        assertReceivable(first, 6_000, 0);
        assertReceivable(second, 5_000, 0);
        assertThat(receivables.get(first).state()).isEqualTo(CollectionState.OPEN);
        assertThat(receipts.allocationsOf(receipt)).hasSize(4);
        assertThat(receipts.allocationsOf(receipt).subList(0, 2)).usingRecursiveFieldByFieldElementComparatorIgnoringFields("effective")
                .isEqualTo(before);
        assertThat(jdbc.sql("SELECT kind || ' ' || amount FROM receipt_returns").query(String.class).single())
                .isEqualTo("CANCELLATION 10000");
        verify(collection).stop(any(), eq(first), any());
        verify(collection).stop(any(), eq(second), any());
        verify(collection, never()).reopen(any(), any(), any(), any(), any());
        assertThat(jdbc.sql("SELECT DISTINCT status FROM subscriptions").query(String.class).single()).isEqualTo("ACTIVE");
        assertThatThrownBy(() -> requestReversal(receipt)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> allocate(receipt, first, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
    }

    /** R07_bad_cancelheld의 순서: 환불하려고 묶은 돈까지 취소한다. */
    @Test
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_묶인_환불이나_돌려준_금액이_있는_수납과_카드_수납은_취소할_수_없다() {
        ReceiptId held = unallocatedDeposit(10_000);
        Approval early = approvedReversal(held);
        requested(held, 1_000);
        assertThatThrownBy(() -> requestReversal(held)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(execute(early)).isEqualTo(ApprovalStatus.STALE);
        assertReceipt(held, 0, 0, 1_000);

        ReceiptId returned = unallocatedDeposit(10_000);
        Refund refund = requested(returned, 1_000);
        manual.transferred(refund.id(), "t-1", "slip", PAID_AT, key(), KIM);
        assertThatThrownBy(() -> requestReversal(returned)).satisfies(is(ErrorCode.INVALID_STATE));

        assertThatThrownBy(() -> requestReversal(unallocated(10_000))).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    @Test
    void 승인한_뒤에_충당을_다른_채권으로_옮겼으면_취소하지_않는다() {
        ReceivableId first = scenario.opened(customer, 5_000);
        ReceivableId second = scenario.opened(customer, 5_000);
        ReceiptId receipt = deposited("txn", 5_000, first);
        Approval approval = approvedReversal(receipt);
        var allocation = receipts.allocationsOf(receipt).getFirst();
        scenario.run(customer, null, context -> settlement.reverseAllocation(context, allocation.id(), allocation.amount(), "정정"));
        allocate(receipt, second, 5_000);
        assertThat(execute(approval)).isEqualTo(ApprovalStatus.STALE);
        assertReceivable(second, 5_000, 5_000);
    }

    /** R03_bad_resendrevives, R03_bad_reregisterlive, R03_bad_reregistertwice의 순서. */
    @Test
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_취소한_입금은_그_수납을_지정해야만_한_번_다시_등록되고_처음_요청이_또_와도_되살아나지_않는다() {
        ReceiptId original = deposited("txn", 10_000, scenario.opened(customer, 0));
        var right = CustomerId.newId();
        assertThatThrownBy(() -> again(original, right, "txn", 10_000)).satisfies(is(ErrorCode.INVALID_STATE));
        reversed(original);

        assertThat(registration.register(bank(customer, "txn", 10_000), "입금 확인", key(), COLLECTOR))
                .isEqualTo(new Recorded(original, false));
        assertReceipt(original, 10_000, 0, 0);
        assertThatThrownBy(() -> registration.register(bank(right, "txn", 10_000), "입금 확인", key(), COLLECTOR))
                .satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> again(original, right, "txn-2", 10_000)).satisfies(is(ErrorCode.INVALID_REQUEST));

        clock.advance(Duration.ofMinutes(1));
        Recorded corrected = again(original, right, "txn", 9_000);
        assertThat(corrected.created()).isTrue();
        assertReceipt(corrected.id(), 0, 0, 0);
        assertThat(registration.details(corrected.id(), COLLECTOR).replaces()).isEqualTo(original);
        assertThat(registration.details(original, COLLECTOR).cancelled()).isTrue();
        assertThat(receipts.findByTransaction("bank", "account-1", "txn").orElseThrow().id()).isEqualTo(corrected.id());

        assertThat(again(original, right, "txn", 9_000)).isEqualTo(new Recorded(corrected.id(), false));
        assertThatThrownBy(() -> again(original, right, "txn", 8_000)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(registration.register(bank(customer, "txn", 10_000), "입금 확인", key(), COLLECTOR))
                .isEqualTo(new Recorded(original, false));
        assertThat(jdbc.sql("SELECT count(*) FROM receipts").query(Long.class).single()).isEqualTo(2);
    }

    private Recorded again(ReceiptId cancelled, CustomerId owner, String txnId, long amount) {
        return registration.registerAgain(cancelled, bank(owner, txnId, amount), "고객 정정", key(), COLLECTOR);
    }
}
