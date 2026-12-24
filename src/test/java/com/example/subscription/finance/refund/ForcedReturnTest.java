package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.integration.inbox.Inbox;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
