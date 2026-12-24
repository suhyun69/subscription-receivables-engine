package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 조정한 뒤의 자동결제(Q37), 미납 정지(Q38), 고객 안내(Q40). */
@IntegrationTest
class CollectionAfterAdjustmentTest extends AdjustmentFixture {

    private static final LocalDate LATER = START.plusDays(12);

    @Autowired
    SubscriptionCommands subscriptionCommands;

    // Q37

    @Test
    void Q37_완납된_청구를_재발행하면_재발행한_날에_자동결제를_다시_예약한다() {
        ReceivableId id = issued(10_000);
        paid(id, 10_000, 10_000);
        clock.moveTo(LATER);
        done(voidInvoice(effective(id), replacement(8_000, false)));
        verifyReopened(id, LATER);
    }

    @Test
    void Q37_취소한_청구를_나중에_재발행해도_재발행한_날에_예약한다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        done(voidInvoice(original));
        verifyNotReopened();
        clock.moveTo(LATER);
        done(reissue(original, 9_000));
        verifyReopened(id, LATER);
    }

    @Test
    void Q37_영원_회차를_유료로_재발행하면_그_회차의_회수_정책으로_예약한다() {
        ReceivableId id = issued(0);
        done(voidInvoice(effective(id), replacement(5_000, false)));
        verifyReopened(id, START);
    }

    @Test
    void Q37_재충당으로_모두_갚았거나_영원으로_재발행하면_예약하지_않는다() {
        ReceivableId paid = issued(10_000);
        paid(paid, 10_000, 10_000);
        done(voidInvoice(effective(paid), replacement(8_000, true)));
        done(voidInvoice(effective(paid), replacement(0, false)));
        verifyNotReopened();
    }

    // Q38

    @Test
    void Q38_감액으로_미수가_없어지면_미납_정지가_풀린다() {
        ReceivableId id = suspended(10_000);
        paid(id, 4_000, 4_000);
        done(credit(id, 5_999));
        assertStatus(id, SubscriptionStatus.SUSPENDED);
        done(credit(id, 1));
        assertStatus(id, SubscriptionStatus.ACTIVE);
    }

    @Test
    void Q38_청구를_취소하면_풀리고_재발행으로_미수가_남으면_풀리지_않는다() {
        ReceivableId id = suspended(10_000);
        done(voidInvoice(effective(id), replacement(8_000, false)));
        assertStatus(id, SubscriptionStatus.SUSPENDED);
        done(voidInvoice(effective(id)));
        assertStatus(id, SubscriptionStatus.ACTIVE);
    }

    /** 이미 미수가 없는 채권을 감액해도 상각한 사실은 그대로이므로 풀지 않는다. */
    @Test
    void Q38_상각으로_미수가_없어진_구독은_풀리지_않는다() {
        ReceivableId id = suspended(10_000);
        done(writeOff(id, 10_000));
        assertStatus(id, SubscriptionStatus.SUSPENDED);
        done(credit(id, 1_000));
        assertAmounts(id, 9_000, 0, 9_000);
        assertStatus(id, SubscriptionStatus.SUSPENDED);
    }

    @Test
    void Q38_운영자가_정지한_구독은_감액해도_풀리지_않는다() {
        ReceivableId id = issued(10_000);
        jdbc.sql("UPDATE subscriptions SET status = 'SUSPENDED', suspended_for = 'OPERATOR'").update();
        done(credit(id, 10_000));
        assertStatus(id, SubscriptionStatus.SUSPENDED);
    }

    // Q39

    @Test
    void Q39_충당을_취소해_미수가_다시_생겨도_정지하거나_자동결제를_예약하지_않는다() {
        ReceivableId id = issued(10_000);
        paid(id, 10_000, 10_000);
        var allocation = receipts.effectiveAllocationsOf(id).getFirst().id();
        run(Void.class, context -> {
            settlement.reverseAllocation(context, allocation, Money.won(4_000), "잘못 충당");
            return null;
        });
        assertAmounts(id, 10_000, 6_000, 0);
        assertStatus(id, SubscriptionStatus.ACTIVE);
        verifyNotReopened();
    }

    // Q40

    @Test
    void Q40_상각으로_끝나면_외부_시스템에만_알리고_고객에게는_안내하지_않는다() {
        ReceivableId writtenOff = issued(10_000);
        Approval executed = done(writeOff(writtenOff, 10_000));
        assertThat(events(executed)).contains("RECEIVABLE_SETTLED");
        assertThat(destinations(executed)).containsOnly("EXTERNAL_SYSTEM");
    }

    @Test
    void Q40_감액으로_끝나면_고객에게도_안내한다() {
        ReceivableId credited = issued(10_000);
        assertThat(destinations(done(credit(credited, 10_000)))).contains("CUSTOMER_NOTIFICATION");
    }

    /** 미납으로 정지된 구독의 채권. */
    private ReceivableId suspended(long amount) {
        ReceivableId id = issued(amount);
        run(Void.class, context -> {
            subscriptionCommands.suspendForArrears(context, subscriptionOf(id));
            return null;
        });
        assertStatus(id, SubscriptionStatus.SUSPENDED);
        return id;
    }

    private SubscriptionId subscriptionOf(ReceivableId id) {
        return receivables.get(id).subscriptionId();
    }

    private void assertStatus(ReceivableId id, SubscriptionStatus expected) {
        assertThat(subscriptions.get(subscriptionOf(id)).status()).isEqualTo(expected);
    }

    private void verifyReopened(ReceivableId id, LocalDate date) {
        var policy = subscriptions.termOn(subscriptionOf(id), START).dunningPolicyId();
        verify(collection).reopen(any(), eq(id), eq(customer), eq(policy), eq(date));
    }

    private void verifyNotReopened() {
        verify(collection, never()).reopen(any(), any(), any(), any(), any());
    }

    /** 이 거래의 채권 완납 이벤트를 받는 곳. */
    private List<String> destinations(Approval executed) {
        assertThat(executed.status()).isEqualTo(ApprovalStatus.EXECUTED);
        return jdbc.sql("""
                SELECT d.destination FROM deliveries d JOIN outbox_events e ON e.event_id = d.event_id
                WHERE e.operation_id = ? AND e.type = 'RECEIVABLE_SETTLED'""")
                .param(executed.executedOperationId().value()).query(String.class).list();
    }
}
