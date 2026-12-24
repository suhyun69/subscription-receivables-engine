package com.example.subscription.payment.application;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.CustomerPaymentService.Outcome;
import com.example.subscription.payment.domain.AttemptKind;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/** 고객이 직접 낸 결제(Q47). 자동결제의 횟수와 예정일에 영향을 주지 않는다. */
@IntegrationTest
@Import(LedgerScenario.class)
class DirectPaymentTest extends PaymentFixture {

    @Test
    void 같은_요청은_한_번만_결제하고_다_내면_회수를_닫는다() {
        ReceivableId id = opened(10_000);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        card();
        provider.willRespond(Behavior.DECLINE_LIMIT);
        String request = key();
        var first = payments.pay(id, request, me);
        assertThat(payments.pay(id, request, me)).isEqualTo(first);
        assertThat(first.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(sent(id)).isEqualTo(1);

        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(collection(id).attemptsSent()).isZero();
        assertThat(provider.approvedCount()).isEqualTo(1);
    }

    /** 직접 낸 결제를 횟수에 넣으면 안 된다(R04_bad_countdirect). 직접 낸 날이 재시도 날짜를 밀어내지도 않는다. */
    @Test
    @TlaInvariant({"R04.R04_02_DirectNotCounted", "R04.R04_02_RetryLimit"})
    void R04_02_직접_낸_결제가_실패해도_자동_재시도의_횟수와_날짜는_그대로다() {
        card();
        ReceivableId id = opened(10_000);
        willRespond(times(20, Behavior.DECLINE_LIMIT));
        payDirectly(id);
        for (int day = 0; day <= 10; day++) {
            collectOn(day);
            payDirectly(id);
        }
        assertThat(store.attemptsOf(id)).filteredOn(a -> a.kind() == AttemptKind.AUTOMATIC)
                .extracting(a -> BusinessTime.dateOf(a.dispatchedAt()))
                .containsExactly(DAY, DAY.plusDays(1), DAY.plusDays(3), DAY.plusDays(7));
        assertThat(store.attemptsOf(id)).filteredOn(PaymentAttempt::direct).hasSize(12);
        assertThat(collection(id).attemptsSent()).isEqualTo(4);
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
    }

    private void payDirectly(ReceivableId id) {
        CollectionCase before = collection(id);
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.FAILED);
        assertThat(collection(id)).isEqualTo(before);
    }

    /** 직접 낸 날을 마지막으로 보낸 날로 세면 수단을 바꾼 날의 재시도를 건너뛴다. */
    @Test
    void 직접_낸_날에_수단을_바꿔도_그날의_자동_재시도는_남아_있다() {
        card();
        ReceivableId id = opened(10_000);
        willRespond(times(2, Behavior.DECLINE_METHOD));
        processor.collectDue();
        on(1);
        payments.pay(id, key(), me);
        card();
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
    }

    /** 명세의 R04_reach_direct가 보여 주는 순서다. */
    @Test
    void 재시도를_모두_쓴_뒤에도_직접_낼_수_있고_다_내면_이용정지가_풀린다() {
        card();
        ReceivableId id = opened(10_000);
        willRespond(times(4, Behavior.DECLINE_LIMIT));
        for (int day = 0; day <= 7; day++) {
            collectOn(day);
        }
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        on(9);
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(balance(id)).isZero();
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(collection(id).attemptsSent()).isEqualTo(4);
    }

    @Test
    @TlaInvariant("R03.R03_04_OneUnresolvedAttempt")
    void R03_04_결과를_모르면_자동결제도_직접_납부도_새로_보내지_않고_실패로_밝혀지면_예정대로_이어_간다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.DECLINE_THEN_LOSE_RESPONSE, Behavior.DECLINE_LIMIT);
        processor.collectDue();
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.CONFIRMING);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.RESULT_PENDING));
        collectOn(1);
        assertThat(sent(id)).isEqualTo(2);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));

        processor.verifyUnresolved();
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.FAILED, AttemptStatus.FAILED);
        assertThat(collection(id).attemptsSent()).isEqualTo(2);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(3));
    }

    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_회수가_중단됐거나_낼_금액이_없으면_직접_낼_수_없다() {
        card();
        ReceivableId stopped = opened(10_000);
        desk.stop(stopped, "고객 요청", key(), KIM);
        assertThatThrownBy(() -> payments.pay(stopped, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        ReceivableId paid = opened(10_000);
        deposit(paid, 10_000);
        assertThatThrownBy(() -> payments.pay(paid, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(sent(stopped) + sent(paid)).isZero();
    }

    @Test
    @TlaInvariant("R04.R04_04_FailureNotified")
    void R04_04_직접_낸_결제가_실패하면_안내하지만_그_실패로_이용을_정지하지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        processor.collectDue();
        on(20);
        chargeAgain(id, 1_000);
        willRespond(times(2, Behavior.DECLINE_METHOD));
        payments.pay(id, key(), me);
        payments.pay(id, key(), me);
        assertThat(events(EventType.PAYMENT_FAILED)).isEqualTo(2);
        assertThat(count("deliveries d JOIN outbox_events e USING (event_id)"
                + " WHERE e.type = 'PAYMENT_FAILED' AND d.destination = 'CUSTOMER_NOTIFICATION'")).isEqualTo(2);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        // 카드가 거절됐어도 자동결제는 예정대로 한다.
        assertThat(status(id)).isEqualTo(CollectionStatus.SCHEDULED);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(20));
    }

    @Test
    void 수단을_바꾸지_않은_회수도_직접_낼_수_있다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_METHOD, Behavior.DECLINE_METHOD);
        processor.collectDue();
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.FAILED);
        assertThat(status(id)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    void 직접_낸_요청이_결제사에_닿지_않았으면_같은_번호로_다시_보낸다() {
        card();
        ReceivableId id = opened(10_000);
        deposit(id, 10_000);
        reverseAllocations(id);
        provider.willRespond(Behavior.LOSE_REQUEST);
        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(Outcome.CONFIRMING);
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(balance(id)).isZero();
        assertThat(collection(id).attemptsSent()).isZero();
    }

    @Test
    void 결제_요청이_막혀_있으면_직접_낼_수_없고_준비한_결제도_남지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        in(gate::turnOff);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        assertThat(attempts(id)).isEmpty();
    }
}
