package com.example.subscription.payment.application;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.CollectionOperationService.ConfirmedResult;
import com.example.subscription.payment.application.PaymentProcessor.Received;
import com.example.subscription.payment.application.PaymentTransactions.Evidence;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

/** 결제의 전송, 결과 확인, 재시도. */
@IntegrationTest
@Import(LedgerScenario.class)
class PaymentProcessorTest extends PaymentFixture {

    @Test
    void 결제일에_전액을_한_번_결제하고_회수를_닫는다() {
        card();
        ReceivableId id = opened(10_000);
        processor.collectDue();
        processor.collectDue();

        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(balance(id)).isZero();
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(events(EventType.PAYMENT_SUCCEEDED)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT payload->>'amountMinor' FROM outbox_events WHERE type = 'PAYMENT_SUCCEEDED'")
                .query(String.class).single()).isEqualTo("10000");
    }

    /** 응답이 없다고 실패로 보지 않고, 확인할 때까지 새 결제를 만들지 않는다(R03_bad_timeoutasfail, R04_bad_timeoutasfail). */
    @Test
    @TlaInvariant({"R03.R03_04_OneUnresolvedAttempt", "R04.R04_01_FailOnlyWithEvidence"})
    void UAT_07_R03_04_R04_01_승인_뒤_응답이_사라지면_미확인으로_두고_조회한_결과로_한_번만_수납한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.APPROVE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.UNKNOWN);
        assertThat(status(id)).isEqualTo(CollectionStatus.VERIFYING);
        assertThat(events(EventType.PAYMENT_UNKNOWN)).isEqualTo(1);
        assertThat(events(EventType.PAYMENT_FAILED)).isZero();

        // 재시도할 날이 돼도 결과를 모르면 보내지 않는다.
        collectOn(1);
        collectOn(3);
        assertThat(attempts(id)).containsExactly(AttemptStatus.UNKNOWN);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.RESULT_PENDING));

        processor.verifyUnresolved();
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(balance(id)).isZero();
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    @TlaInvariant("R04.R04_01_FailOnlyWithEvidence")
    void UAT_07_R04_01_조회해도_모르면_며칠이_지나도_실패로_바꾸지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.KEEP_PROCESSING);
        processor.collectDue();
        for (int day = 1; day <= 30; day++) {
            collectOn(day);
            processor.verifyUnresolved();
        }
        assertThat(attempts(id)).containsExactly(AttemptStatus.UNKNOWN);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");

        provider.finish("charge:" + last(id).requestKey());
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(count("receipts")).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R04.R04_01_FailOnlyWithEvidence")
    void UAT_07_R04_01_거절_응답이_사라져도_조회한_뒤에만_실패로_확정하고_재시도한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        assertThat(events(EventType.PAYMENT_FAILED)).isZero();
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED);
        assertThat(events(EventType.PAYMENT_FAILED)).isEqualTo(1);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));
        collectOn(1);
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
    }

    @Test
    void UAT_07_보내기로_저장한_직후_죽으면_받은_적이_없음을_확인하고_같은_번호로_다시_보낸다() {
        card();
        ReceivableId id = opened(10_000);
        AttemptId attempt = transactions.prepare(id).attempt();
        assertThat(transactions.dispatch(attempt)).isTrue();
        String requestKey = last(id).requestKey();

        // 앞선 프로세스가 아직 응답을 기다리는 중일 수 있다.
        processor.collectDue();
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.DISPATCHING);

        clock.advance(PaymentProcessor.RESPONSE_WAIT);
        processor.collectDue();
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(last(id).requestKey()).isEqualTo(requestKey);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
    }

    @Test
    void UAT_07_승인을_받고_저장하기_전에_죽어도_두_번_출금하지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        AttemptId attempt = transactions.prepare(id).attempt();
        transactions.dispatch(attempt);
        sendThenDie(attempt);

        clock.advance(PaymentProcessor.RESPONSE_WAIT);
        processor.collectDue();
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(count("receipts")).isEqualTo(1);
    }

    @Test
    void 준비만_하고_죽으면_다음_실행이_이어서_보낸다() {
        card();
        ReceivableId id = opened(10_000);
        transactions.prepare(id);
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
    }

    @Test
    void 요청이_닿지_않을_때마다_다시_보내도_횟수는_하나다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.LOSE_REQUEST, Behavior.LOSE_REQUEST, Behavior.LOSE_REQUEST);
        processor.collectDue();
        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofMinutes(5));
            processor.verifyUnresolved();
        }
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
        assertThat(events(EventType.PAYMENT_UNKNOWN)).isEqualTo(1);
    }

    /** 결과를 모르는 사이 완납되거나 중단됐으면 다시 보내지 않는다. */
    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_받은_적이_없는_요청도_받을_돈이_없거나_중단됐으면_다시_보내지_않는다() {
        card();
        ReceivableId paid = opened(10_000);
        ReceivableId stopped = opened(10_000);
        provider.willRespond(Behavior.LOSE_REQUEST, Behavior.LOSE_REQUEST);
        processor.collectDue();
        deposit(paid, 10_000);
        in(context -> schedule.stop(context, stopped, "상각"));
        clock.advance(Duration.ofMinutes(5));
        processor.verifyUnresolved();
        assertThat(provider.approvedCount()).isZero();
        assertThat(attempts(paid)).containsExactly(AttemptStatus.UNKNOWN);
        assertThat(attempts(stopped)).containsExactly(AttemptStatus.UNKNOWN);

        // 담당자가 출금되지 않았음을 확인하면 끝난다(Q02).
        desk.confirm(last(paid).id(), new ConfirmedResult(false, null, null, "결제사 화면"), "출금 없음", key(), KIM);
        assertThat(status(paid)).isEqualTo(CollectionStatus.CLOSED);
        desk.confirm(last(stopped).id(), new ConfirmedResult(false, null, null, "결제사 화면"), "출금 없음", key(), KIM);
        assertThat(status(stopped)).isEqualTo(CollectionStatus.STOPPED);
    }

    @Test
    void 담당자가_증빙으로_출금을_확인하면_수납하고_이미_정해진_결과는_바꿀_수_없다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.KEEP_PROCESSING);
        processor.collectDue();
        AttemptId attempt = last(id).id();
        var charged = new ConfirmedResult(true, "txn-manual", time.now(), "결제사 화면");
        assertThatThrownBy(() -> desk.confirm(attempt, charged, " ", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> desk.confirm(attempt, charged, "확인", key(), me)).satisfies(is(ErrorCode.FORBIDDEN));
        String request = key();
        desk.confirm(attempt, charged, "확인", request, KIM);
        desk.confirm(attempt, charged, "확인", request, KIM);
        assertThat(balance(id)).isZero();
        assertThat(count("receipts")).isEqualTo(1);
        assertThatThrownBy(() -> desk.confirm(attempt, new ConfirmedResult(false, null, null, "화면"), "정정", key(), KIM))
                .satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    void UAT_08_한도_초과와_일시_장애는_재시도하고_카드_만료는_결제수단_변경을_기다린다() {
        card();
        ReceivableId limit = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        assertThat(last(limit).failureClass()).isEqualTo(FailureClass.LIMIT_EXCEEDED);
        assertThat(status(limit)).isEqualTo(CollectionStatus.WAITING_RETRY);

        ReceivableId transientError = opened(10_000);
        provider.willRespond(Behavior.DECLINE_TRANSIENT);
        processor.collectDue();
        assertThat(last(transientError).failureClass()).isEqualTo(FailureClass.TRANSIENT);
        assertThat(collection(transientError).nextAttemptOn()).isEqualTo(DAY.plusDays(1));

        ReceivableId expired = opened(10_000);
        provider.willRespond(Behavior.DECLINE_METHOD);
        processor.collectDue();
        assertThat(last(expired).failureClass()).isEqualTo(FailureClass.METHOD_INVALID);
        assertThat(status(expired)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        assertThat(events(EventType.PAYMENT_FAILED)).isEqualTo(3);

        collectOn(1);
        assertThat(attempts(limit)).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
        assertThat(attempts(transientError)).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
        assertThat(attempts(expired)).containsExactly(AttemptStatus.FAILED);

        on(2);
        card();
        assertThat(collection(expired).nextAttemptOn()).isEqualTo(DAY.plusDays(3));
        collectOn(3);
        var view = desk.find(expired, KIM);
        assertThat(view.attempts()).extracting(a -> a.status()).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
        assertThat(view.remaining().amount()).isZero();
        assertThat(view.collection().attemptsSent()).isEqualTo(2);
    }

    @Test
    @TlaInvariant({"R04.R04_02_RetryLimit", "R03.R03_03_RetryKeepsReceivable"})
    void R04_02_R03_03_재시도가_모두_실패하면_네_번에서_멈추고_이용을_정지하며_채권은_그대로다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.DECLINE_TRANSIENT, Behavior.DECLINE_LIMIT, Behavior.DECLINE_LIMIT);
        for (int day = 0; day <= 20; day++) {
            if (day == 7) {
                assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
            }
            collectOn(day);
        }
        assertThat(store.attemptsOf(id)).extracting(a -> BusinessTime.dateOf(a.dispatchedAt()))
                .containsExactly(DAY, DAY.plusDays(1), DAY.plusDays(3), DAY.plusDays(7));
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        assertThat(count("receivables")).isEqualTo(1);
        assertThat(receivables.get(id).principal().amount()).isEqualTo(10_000);
        assertThat(receivables.movements(id)).hasSize(1);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));

        // 입금으로 모두 내면 정지가 풀리고 회수를 닫는다.
        deposit(id, 10_000);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        processor.closeFinished();
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    @TlaInvariant("R04.R04_02_RetryLimit")
    void R04_02_결제수단을_바꿔도_횟수를_다시_세지_않는다() {
        ReceivableId id = opened(10_000);
        card();
        provider.willRespond(Behavior.DECLINE_METHOD, Behavior.DECLINE_METHOD, Behavior.DECLINE_METHOD, Behavior.DECLINE_METHOD);
        for (int day = 0; day <= 20; day++) {
            collectOn(day);
            card();
        }
        assertThat(sent(id)).isEqualTo(4);
        assertThat(collection(id).attemptsSent()).isEqualTo(4);
        assertThat(status(id)).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
    }

    @Test
    void 밀린_재시도는_한_번만_한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.DECLINE_LIMIT);
        processor.collectDue();
        collectOn(5);
        processor.collectDue();
        assertThat(sent(id)).isEqualTo(2);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(7));
    }

    /** 실패와 안내 요청은 한 거래다(R04_bad_notifyafter). */
    @Test
    @TlaInvariant("R04.R04_04_FailureNotified")
    void R04_04_확정_실패마다_고객_안내를_한_번_요청한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.DECLINE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        collectOn(1);
        processor.verifyUnresolved();
        processor.receive(last(id).requestKey());
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.FAILED);
        assertThat(count("""
                payment_attempts a WHERE a.status = 'FAILED' AND 1 = (
                    SELECT count(*) FROM outbox_events e JOIN deliveries d ON d.event_id = e.event_id
                    JOIN audit_logs u ON u.operation_id = e.operation_id AND u.entity_id = a.id
                    WHERE e.aggregate_id = a.id AND e.type = 'PAYMENT_FAILED' AND d.destination = 'CUSTOMER_NOTIFICATION')"""))
                .isEqualTo(2);
    }

    /** 준비할 때만 잔액을 보면 안 된다(R04_bad_checkatprepare). */
    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_준비한_뒤_완납되거나_중단되면_보내지_않는다() {
        card();
        ReceivableId paid = opened(10_000);
        AttemptId first = transactions.prepare(paid).attempt();
        deposit(paid, 10_000);
        assertThat(transactions.dispatch(first)).isFalse();
        assertThat(attempts(paid)).containsExactly(AttemptStatus.CANCELLED_UNSENT);
        assertThat(status(paid)).isEqualTo(CollectionStatus.CLOSED);

        ReceivableId stopped = opened(10_000);
        AttemptId second = transactions.prepare(stopped).attempt();
        desk.stop(stopped, "고객 요청", key(), KIM);
        assertThat(store.attempt(second).status()).isEqualTo(AttemptStatus.CANCELLED_UNSENT);
        assertThatThrownBy(() -> transactions.dispatch(second)).isInstanceOf(NothingToDo.class);
        collectOn(1);
        assertThatThrownBy(() -> payments.pay(stopped, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(provider.approvedCount()).isZero();
        assertThat(sent(paid) + sent(stopped)).isZero();
    }

    @Test
    void 준비한_뒤_일부_입금되거나_수단이_바뀌면_새_금액과_새_수단으로_다시_준비한다() {
        card();
        ReceivableId id = opened(10_000);
        transactions.prepare(id);
        deposit(id, 4_000);
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.CANCELLED_UNSENT, AttemptStatus.SUCCEEDED);
        assertThat(last(id).amount().amount()).isEqualTo(6_000);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
        assertThat(count("receipts")).isEqualTo(2);

        ReceivableId other = opened(5_000);
        transactions.prepare(other);
        var changed = card();
        processor.collectDue();
        assertThat(attempts(other)).containsExactly(AttemptStatus.CANCELLED_UNSENT, AttemptStatus.SUCCEEDED);
        assertThat(last(other).paymentMethodId()).isEqualTo(changed.id());
    }

    @Test
    void 결제_요청이_막혀_있으면_보내지_않고_결과_조회는_계속한다() {
        card();
        ReceivableId unknown = opened(10_000);
        provider.willRespond(Behavior.APPROVE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        ReceivableId waiting = opened(10_000);
        AttemptId prepared = transactions.prepare(waiting).attempt();
        in(gate::turnOff);
        processor.collectDue();
        assertThatThrownBy(() -> transactions.dispatch(prepared)).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        assertThat(attempts(waiting)).containsExactly(AttemptStatus.PREPARED);
        processor.verifyUnresolved();
        assertThat(attempts(unknown)).containsExactly(AttemptStatus.SUCCEEDED);
    }

    @Test
    void 결과를_모르는_사이_입금된_결제가_성공하면_초과분은_미충당으로_남는다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.APPROVE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        deposit(id, 7_000);
        processor.verifyUnresolved();
        assertThat(balance(id)).isZero();
        assertThat(jdbc.sql("SELECT sum(gross - allocated)::bigint FROM receipts").query(Long.class).single()).isEqualTo(7_000);
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    void 실패로_확정한_결제가_성공으로_밝혀지면_수납하고_차이_건을_등록한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        String requestKey = last(id).requestKey();
        provider.finish("charge:" + requestKey);
        assertThat(processor.receive(requestKey)).isEqualTo(Received.REFLECTED);
        assertThat(processor.receive(requestKey)).isEqualTo(Received.REFLECTED);
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(balance(id)).isZero();
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(openedCases()).containsExactly(
                new OpenedCase(DifferenceCategory.TIMING_DIFFERENCE.name(), last(id).id().value(), null));
        collectOn(1);
        assertThat(sent(id)).isEqualTo(1);
    }

    @Test
    void 실패로_알던_결제가_다음_결제를_보낸_뒤_성공으로_밝혀져도_받은_돈을_모두_남긴다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.APPROVE_THEN_LOSE_RESPONSE);
        processor.collectDue();
        String first = last(id).requestKey();
        collectOn(1);
        provider.finish("charge:" + first);
        processor.receive(first);
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED, AttemptStatus.UNKNOWN);
        assertThat(status(id)).isEqualTo(CollectionStatus.VERIFYING);
        processor.verifyUnresolved();
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(jdbc.sql("SELECT sum(gross)::bigint FROM receipts").query(Long.class).single()).isEqualTo(20_000);
        assertThat(balance(id)).isZero();
    }

    @Test
    void 이미_확정한_거래와_다른_거래로_승인됐다고_하면_반영하지_않고_사람에게_넘긴다() {
        card();
        ReceivableId id = opened(10_000);
        processor.collectDue();
        provider.finish("charge:" + last(id).requestKey());
        assertThat(processor.receive(last(id).requestKey())).isEqualTo(Received.NEEDS_REVIEW);
        assertThat(count("receipts")).isEqualTo(1);
    }

    @Test
    void 요청과_다른_금액으로_승인됐으면_받은_금액대로_수납하고_차이_건을_등록한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.KEEP_PROCESSING);
        processor.collectDue();
        transactions.learn(last(id).id(), new Evidence(new Result.Succeeded("txn-1", Money.won(9_000), time.now()),
                PaymentTransactions.SYSTEM, key(), "조회", null));
        assertThat(balance(id)).isEqualTo(1_000);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));
        assertThat(openedCases()).containsExactly(
                new OpenedCase(DifferenceCategory.AMOUNT_MISMATCH.name(), last(id).id().value(), -1_000L));
    }

    @Test
    void 해지된_구독의_채권도_예정대로_결제한다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        jdbc.sql("UPDATE subscriptions SET status = 'CANCELLED' WHERE id = ?")
                .param(receivables.get(id).subscriptionId().value()).update();
        collectOn(1);
        assertThat(attempts(id)).containsExactly(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED);
    }

    @Test
    void 고객이_직접_내면_같은_요청은_한_번만_결제하고_횟수에_든다() {
        ReceivableId id = opened(10_000);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        card();
        provider.willRespond(Behavior.DECLINE_LIMIT);
        String request = key();
        var first = payments.pay(id, request, me);
        assertThat(payments.pay(id, request, me)).isEqualTo(first);
        assertThat(first.outcome()).isEqualTo(CustomerPaymentService.Outcome.FAILED);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY.plusDays(1));

        assertThat(payments.pay(id, key(), me).outcome()).isEqualTo(CustomerPaymentService.Outcome.SUCCEEDED);
        assertThatThrownBy(() -> payments.pay(id, key(), me)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(List.of(sent(id), provider.approvedCount())).containsExactly(2L, 1L);
    }

    @Test
    void 결제수단이_없으면_등록할_때까지_기다렸다가_다음_예정일에_결제한다() {
        ReceivableId id = opened(10_000);
        processor.collectDue();
        assertThat(status(id)).isEqualTo(CollectionStatus.NEEDS_METHOD);
        assertThat(attempts(id)).isEmpty();
        card();
        assertThat(collection(id).nextAttemptOn()).isEqualTo(DAY);
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
    }

    /** @param categories 쉼표로 이은 차이 유형 */
    private record OpenedCase(String categories, UUID internalId, Long amountDifference) {
    }

    private List<OpenedCase> openedCases() {
        return jdbc.sql("""
                SELECT array_to_string(categories, ',') AS categories, internal_id, amount_difference
                FROM reconciliation_cases ORDER BY opened_at""").query(OpenedCase.class).list();
    }
}
