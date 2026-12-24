package com.example.subscription.payment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/** 결제수단이 바뀌기를 기다리며 멈춘 회수의 이용정지(Q46). 마지막 재시도일은 3월 9일이다. */
@IntegrationTest
@Import(LedgerScenario.class)
class MethodWaitTest extends PaymentFixture {

    /** 카드 만료로 멈춘 회수. 한 번만 보냈으므로 횟수는 세 번 남아 있다. */
    private ReceivableId expired() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_METHOD);
        processor.collectDue();
        assertThat(status(id)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        return id;
    }

    private void suspendOn(int day) {
        on(day);
        processor.suspendUnpaidWaitingForMethod();
    }

    private long judged() {
        return count("audit_logs WHERE action = 'PAYMENT_METHOD_WAIT_ENDED'");
    }

    @Test
    @TlaInvariant("R04.R04_06_SubscriptionKeepsReceivable")
    void R04_06_마지막_재시도일까지는_정지하지_않고_다음_날_정지하며_채권은_그대로다() {
        ReceivableId id = expired();
        for (int day = 0; day <= 7; day++) {
            suspendOn(day);
            assertThat(subscriptionStatus(id)).as("%d일 뒤", day).isEqualTo("ACTIVE");
        }
        suspendOn(8);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        assertThat(balance(id)).isEqualTo(10_000);
        assertThat(receivables.movements(id)).hasSize(1);
        assertThat(status(id)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        assertThat(sent(id)).isEqualTo(1);

        deposit(id, 10_000);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        suspendOn(9);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
    }

    @Test
    void 며칠_멈췄다_돌아도_한_번만_정지하고_담당자가_푼_뒤에_다시_정지하지_않는다() {
        ReceivableId id = expired();
        suspendOn(15);
        processor.suspendUnpaidWaitingForMethod();
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        jdbc.sql("UPDATE subscriptions SET status = 'ACTIVE', suspended_for = NULL WHERE id = ?")
                .param(receivables.get(id).subscriptionId().value()).update();
        suspendOn(16);
        card();
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        assertThat(judged()).isEqualTo(1);
    }

    @Test
    void 처음부터_수단이_없던_회수도_같다() {
        ReceivableId id = opened(10_000);
        processor.collectDue();
        suspendOn(7);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        suspendOn(8);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
    }

    @Test
    void 기한_안에_수단을_바꾸면_정지하지_않고_남은_예정일에_결제한다() {
        ReceivableId id = expired();
        on(6);
        card();
        suspendOn(7);
        processor.collectDue();
        suspendOn(8);
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        assertThat(judged()).isZero();
    }

    /** 수단을 바꾸면 기다리는 회수가 아니게 되므로 작업이 나중에 찾지 못한다. */
    @Test
    void 마지막_재시도일이_지난_뒤_작업보다_먼저_수단을_바꿔도_정지하고_직접_내면_풀린다() {
        ReceivableId id = expired();
        on(8);
        card();
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        payments.pay(id, key(), me);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    void 추가_청구로_기준일이_바뀌면_새_마지막_재시도일로_판단한다() {
        ReceivableId id = expired();
        suspendOn(8);
        deposit(id, 10_000);
        on(20);
        chargeAgain(id, 2_000);
        assertThat(status(id)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        suspendOn(27);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        suspendOn(28);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        assertThat(judged()).isEqualTo(2);
    }

    @Test
    void 충당을_취소해_되살아난_미수로는_정지하지_않는다() {
        ReceivableId id = expired();
        deposit(id, 10_000);
        reverseAllocations(id);
        suspendOn(8);
        assertThat(balance(id)).isEqualTo(10_000);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
    }

    @Test
    void 직접_낸_결제의_결과를_모르면_나올_때까지_정지를_미룬다() {
        ReceivableId id = expired();
        on(7);
        provider.willRespond(Behavior.DECLINE_THEN_LOSE_RESPONSE);
        payments.pay(id, key(), me);
        suspendOn(8);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        processor.verifyUnresolved();
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        processor.suspendUnpaidWaitingForMethod();
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
    }

    @Test
    void 결제_요청이_막혀_있는_동안에는_정지하지_않고_풀린_뒤에_정지한다() {
        ReceivableId id = expired();
        in(gate::turnOff);
        suspendOn(8);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        in(gate::turnOn);
        processor.suspendUnpaidWaitingForMethod();
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
    }
}
