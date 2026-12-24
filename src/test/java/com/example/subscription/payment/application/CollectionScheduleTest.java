package com.example.subscription.payment.application;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/** 회수 일정의 예약, 재시작, 이동, 중단과 연체 알림. */
@IntegrationTest
@Import(LedgerScenario.class)
class CollectionScheduleTest extends PaymentFixture {

    /** 다시 시작할 때 횟수를 0으로 되돌리면 안 된다(R04_bad_resetoncharge). */
    @Test
    @TlaInvariant("R04.R04_02_RetryLimit")
    void R04_02_끝난_회수를_몇_번_다시_시작해도_보낸_결제는_네_번을_넘지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        processor.collectDue();
        for (int i = 1; i <= 6; i++) {
            on(i * 10);
            chargeAgain(id, 1_000);
            assertThat(status(id)).isEqualTo(i < 4 ? CollectionStatus.SCHEDULED : CollectionStatus.EXHAUSTED);
            processor.collectDue();
        }
        assertThat(sent(id)).isEqualTo(4);
        assertThat(collection(id).attemptsSent()).isEqualTo(4);
        assertThat(balance(id)).isEqualTo(3_000);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
    }

    @Test
    void 다시_시작한_회수는_그날부터_재시도_간격을_세고_남은_횟수만_쓴다() {
        card();
        ReceivableId id = opened(10_000);
        processor.collectDue();
        on(20);
        chargeAgain(id, 1_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.DECLINE_LIMIT, Behavior.DECLINE_LIMIT);
        for (int day = 20; day <= 40; day++) {
            collectOn(day);
        }
        assertThat(store.attemptsOf(id)).extracting(a -> BusinessTime.dateOf(a.dispatchedAt()))
                .containsExactly(DAY, DAY.plusDays(20), DAY.plusDays(21), DAY.plusDays(23));
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
    }

    @Test
    void 입금으로_끝났지만_아직_닫지_않은_회수도_추가_청구일에_다시_시작한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        deposit(id, 10_000);
        assertThat(status(id)).isEqualTo(CollectionStatus.WAITING_RETRY);
        chargeAgain(id, 1_000);
        assertThat(collection(id).initialCollectionDate()).isEqualTo(DAY);
        on(5);
        ReceivableId late = opened(10_000);
        deposit(late, 10_000);
        chargeAgain(late, 2_000);
        assertThat(collection(late).nextAttemptOn()).isEqualTo(DAY.plusDays(5));
        assertThat(collection(late).initialCollectionDate()).isEqualTo(DAY.plusDays(5));
    }

    @Test
    void 회수_중이면_추가_청구가_있어도_일정을_그대로_둔다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        chargeAgain(id, 1_000);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));
        assertThat(status(id)).isEqualTo(CollectionStatus.WAITING_RETRY);
        collectOn(1);
        assertThat(last(id).amount().amount()).isEqualTo(11_000);
    }

    @Test
    void 중단된_회수는_다시_시작하지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        in(context -> schedule.stop(context, id, "상각"));
        in(context -> schedule.stop(context, id, "차지백"));
        chargeAgain(id, 1_000);
        processor.collectDue();
        assertThat(collection(id).stopReason()).isEqualTo("상각");
        assertThat(attempts(id)).isEmpty();
        // 일정이 없는 채권의 중단은 무시한다.
        ReceivableId none = scenario.opened(customer, 1_000);
        in(context -> schedule.stop(context, none, "상각"));
        assertThat(store.findCase(none)).isEmpty();
    }

    @Test
    void 일정이_없던_0원_회차는_처음으로_예약한다() {
        card();
        ReceivableId id = scenario.opened(customer, 1_000);
        PolicyVersionId policy = policy();
        in(context -> schedule.reopen(context, id, customer, policy, context.today()));
        assertThat(collection(id).attemptsSent()).isZero();
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
    }

    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_보낸_결제의_결과가_실패여도_중단된_회수는_다시_결제하지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        in(context -> schedule.stop(context, id, "상각"));
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED);
        assertThat(status(id)).isEqualTo(CollectionStatus.STOPPED);
        collectOn(1);
        assertThat(sent(id)).isEqualTo(1);
    }

    @Test
    void 충당을_취소해_되살아난_미수는_회수가_닫혔든_아니든_자동으로_결제하지_않는다() {
        card();
        ReceivableId closed = opened(10_000);
        processor.collectDue();
        ReceivableId notYetClosed = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        deposit(notYetClosed, 10_000);
        reverseAllocations(closed);
        reverseAllocations(notYetClosed);
        assertThat(balance(closed) + balance(notYetClosed)).isEqualTo(20_000);
        for (int day = 1; day <= 8; day++) {
            collectOn(day);
        }
        assertThat(sent(closed)).isEqualTo(1);
        assertThat(sent(notYetClosed)).isEqualTo(1);
        assertThat(status(notYetClosed)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(subscriptionStatus(closed)).isEqualTo("ACTIVE");

        // 고객이 직접 내는 것은 된다. 실패해도 자동으로 이어지지 않는다.
        provider.willRespond(Behavior.DECLINE_LIMIT);
        payments.pay(closed, key(), me);
        assertThat(status(closed)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(closed)).isEqualTo("ACTIVE");
        for (int day = 9; day <= 12; day++) {
            collectOn(day);
        }
        assertThat(sent(closed)).isEqualTo(2);
    }

    @Test
    void 첫_결제일은_보내기_전에만_옮길_수_있다() {
        card();
        ReceivableId id = opened(10_000);
        AttemptId prepared = transactions.prepare(id).attempt();
        in(context -> schedule.moveTo(context, id, DAY.plusDays(4)));
        assertThat(store.attempt(prepared).status()).isEqualTo(AttemptStatus.CANCELLED_UNSENT);
        collectOn(3);
        assertThat(sent(id)).isZero();
        provider.willRespond(Behavior.DECLINE_LIMIT);
        collectOn(4);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(5));
        assertThatThrownBy(() -> in(context -> schedule.moveTo(context, id, DAY.plusDays(6))))
                .satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    void 납부기한_다음_날_미수가_남은_채권만_한_번_알린다() {
        ReceivableId unpaid = opened(10_000);
        ReceivableId paid = opened(10_000);
        deposit(paid, 10_000);
        on(7);
        overdue.notifyOverdue();
        assertThat(events(EventType.RECEIVABLE_OVERDUE)).isZero();
        for (int day = 8; day <= 12; day++) {
            on(day);
            overdue.notifyOverdue();
            overdue.notifyOverdue();
        }
        assertThat(events(EventType.RECEIVABLE_OVERDUE)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT aggregate_id FROM outbox_events WHERE type = 'RECEIVABLE_OVERDUE'")
                .query(UUID.class).single()).isEqualTo(unpaid.value());
    }
}
