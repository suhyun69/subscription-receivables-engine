package com.example.subscription.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.subscription.application.ChangeStatus;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.junit.jupiter.api.Test;

class SubscriptionServiceTest extends SubscriptionTestSupport {

    private static final Actor WORKER = Actor.system("test");

    @Test
    void R01_03_구독마다_가입일과_요금제와_주기와_기준일과_할인과_상태가_있다() {
        var discount = data.policy("DISCOUNT", "{\"percent\": 10, \"fixedAmount\": {\"amount\": 500}, \"cycles\": 3}");
        Subscription started = service.start(new NewSubscription(customer, basic, billingPolicy, discount, dunningPolicy),
                "가입", key(), OPERATOR);

        var details = service.details(started.id(), self);

        assertThat(details.subscription().joinedOn()).isEqualTo(JOINED);
        assertThat(details.subscription().anchorDay()).isEqualTo(2);
        assertThat(details.subscription().status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(details.plan().id()).isEqualTo(basic);
        assertThat(details.billingInterval()).isEqualTo("MONTHLY");
        assertThat(details.term().discountPolicyId()).isEqualTo(discount);
        assertThat(details.entitled()).isTrue();
        assertThat(queries.termOn(started.id(), JOINED)).isEqualTo(details.term());
        assertThat(queries.findByCustomer(customer)).containsExactly(details.subscription());
    }

    @Test
    void 권한이_없으면_시작하거나_정지할_수_없고_다른_고객의_구독은_보이지_않는다() {
        var request = new NewSubscription(customer, basic, billingPolicy, null, dunningPolicy);
        assertThatThrownBy(() -> service.start(request, "가입", key(), self)).satisfies(is(ErrorCode.FORBIDDEN));
        SubscriptionId id = start(basic).id();
        assertThatThrownBy(() -> service.suspend(id, "정지", key(), self)).satisfies(is(ErrorCode.FORBIDDEN));
        // 다른 역할이 함께 있어도 남의 구독을 바꿀 수 없다.
        var other = new Actor("other", Set.of(Role.CUSTOMER, Role.SUPPORT_READONLY), CustomerId.newId());
        assertThatThrownBy(() -> changes.preview(id, cancel(), other)).satisfies(is(ErrorCode.NOT_FOUND));
        var stranger = new Actor("other", Set.of(Role.CUSTOMER), CustomerId.newId());
        assertThatThrownBy(() -> service.details(id, stranger)).satisfies(is(ErrorCode.NOT_FOUND));
    }

    @Test
    void 없는_정책이나_다른_종류의_정책으로는_시작할_수_없다() {
        assertThatThrownBy(() -> service.start(new NewSubscription(customer, basic, dunningPolicy, null, dunningPolicy),
                "가입", key(), OPERATOR)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThat(queries.findByCustomer(customer)).isEmpty();
    }

    @Test
    void 회차를_확정하면_다음_회차로_넘어가고_같은_회차를_두_번_넘기지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        assertThat(queries.get(id).nextCycleNumber()).isEqualTo(2);
        assertThat(queries.get(id).nextServiceStart()).isEqualTo(NEXT);
        assertThatThrownBy(() -> inOperation(OperationType.FINALIZE_CYCLE, OPERATOR,
                context -> commands.advanceCycle(context, id, 1, NEXT.plusMonths(1)))).satisfies(is(ErrorCode.VERSION_CONFLICT));
        assertThat(queries.findDueForBilling(NEXT.minusDays(1), 10)).isEmpty();
        assertThat(queries.findDueForBilling(NEXT, 10)).extracting(Subscription::id).containsExactly(id);
    }

    @Test
    @TlaInvariant("R01.R01_05_AllowedTransitions")
    void R01_05_해지된_구독은_미납을_모두_내도_되살아나지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        arrears(id);
        schedule(id, cancel());
        applyOn(id, NEXT);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);

        inOperation(OperationType.RECORD_RECEIPT, WORKER, context -> commands.restoreAfterArrears(context, id));

        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThatThrownBy(() -> service.restore(id, "해제", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> service.suspend(id, "정지", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_STATE));
        for (var request : List.of(resume(), pause(), cancel(), anchor(9), plan(data.planVersion(Money.won(5_000))))) {
            assertThatThrownBy(() -> changes.preview(id, request, self)).satisfies(is(ErrorCode.INVALID_STATE));
        }
    }

    @Test
    @TlaInvariant("R01.R01_05_AllowedTransitions")
    void R01_05_정지와_해제와_재개는_허용된_상태에서만_된다() {
        SubscriptionId id = startedWithFirstCycle();
        assertThatThrownBy(() -> service.restore(id, "해제", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> changes.preview(id, resume(), self)).satisfies(is(ErrorCode.INVALID_STATE));

        assertThat(service.suspend(id, "이용 제한", key(), OPERATOR).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        assertThat(service.details(id, self).entitled()).isFalse();
        assertThatThrownBy(() -> service.suspend(id, "정지", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> changes.preview(id, resume(), self)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> changes.preview(id, pause(), self)).satisfies(is(ErrorCode.INVALID_STATE));

        clock.moveTo(JOINED.plusDays(1));
        assertThat(service.restore(id, "해제", key(), OPERATOR).status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(service.details(id, self).entitled()).isTrue();
    }

    @Test
    void 운영자가_정지한_구독은_미수를_내도_저절로_풀리지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        service.suspend(id, "이용 제한", key(), OPERATOR);
        inOperation(OperationType.RECORD_RECEIPT, WORKER, context -> commands.restoreAfterArrears(context, id));
        inOperation(OperationType.RESOLVE_PAYMENT, WORKER, context -> commands.suspendForArrears(context, id));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
    }

    @Test
    void 미수가_남아_있으면_운영자도_이용정지를_풀_수_없다() {
        SubscriptionId id = startedWithFirstCycle();
        CycleId cycle = new CycleId(jdbc.sql("SELECT id FROM billing_cycles").query(java.util.UUID.class).single());
        data.receivable(cycle, Money.won(10_000));
        inOperation(OperationType.RESOLVE_PAYMENT, WORKER, context -> commands.suspendForArrears(context, id));
        assertThatThrownBy(() -> service.restore(id, "해제", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
    }

    @Test
    void 이용정지가_풀린_날이_새_기준일이_되고_이미_확정한_기간은_다시_청구하지_않는다() {
        SubscriptionId within = startedWithFirstCycle();
        suspendAndRestore(within, LocalDate.of(2026, 3, 20));
        assertThat(queries.get(within)).satisfies(restarted(20, NEXT));

        clock.moveTo(JOINED);
        SubscriptionId after = startedWithFirstCycle();
        suspendAndRestore(after, LocalDate.of(2026, 4, 25));
        assertThat(queries.get(after)).satisfies(restarted(25, LocalDate.of(2026, 4, 25)));
    }

    @Test
    void 이용정지_중에_해지를_예약하고_미수를_내면_새_회차를_청구하지_않고_해지한다() {
        SubscriptionId id = startedWithFirstCycle();
        inOperation(OperationType.RESOLVE_PAYMENT, WORKER, context -> commands.suspendForArrears(context, id));
        clock.moveTo(LocalDate.of(2026, 4, 25));
        schedule(id, cancel());
        inOperation(OperationType.RECORD_RECEIPT, WORKER, context -> commands.restoreAfterArrears(context, id));

        assertThat(queries.findDueForBilling(LocalDate.of(2026, 4, 25), 10)).isEmpty();
        applyOn(id, LocalDate.of(2026, 4, 26));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
    }

    @Test
    @TlaInvariant("R04.R04_06_SubscriptionKeepsReceivable")
    void R04_06_UAT_12_미납인_채로_정지하고_해지해도_채권은_그대로이고_새_청구만_멈춘다() {
        SubscriptionId id = startedWithFirstCycle();
        arrears(id);
        String before = receivables();

        inOperation(OperationType.RESOLVE_PAYMENT, WORKER, context -> commands.suspendForArrears(context, id));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        assertThat(queries.findDueForBilling(NEXT.plusYears(1), 10)).isEmpty();
        assertThat(receivables()).isEqualTo(before);
        assertThat(count("deliveries d JOIN outbox_events e USING (event_id)",
                "e.type = 'SUBSCRIPTION_SUSPENDED' AND d.destination = 'CUSTOMER_NOTIFICATION'")).isEqualTo(1);

        var cancellation = schedule(id, cancel());
        clock.moveTo(NEXT);
        changes.applyCancellationsWithoutBilling(10);

        assertThat(find(cancellation).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(queries.findDueForBilling(NEXT.plusYears(1), 10)).isEmpty();
        assertThat(receivables()).isEqualTo(before);
    }

    @Test
    void 같은_요청_번호로_다시_시작하면_구독은_하나다() {
        var request = new NewSubscription(customer, basic, billingPolicy, null, dunningPolicy);
        Subscription first = service.start(request, "가입", "k", OPERATOR);
        assertThat(service.start(request, "가입", "k", OPERATOR)).isEqualTo(first);
        assertThat(queries.findByCustomer(customer)).hasSize(1);
    }

    private void suspendAndRestore(SubscriptionId id, LocalDate restoredOn) {
        inOperation(OperationType.RESOLVE_PAYMENT, WORKER, context -> commands.suspendForArrears(context, id));
        clock.moveTo(restoredOn);
        inOperation(OperationType.RECORD_RECEIPT, WORKER, context -> commands.restoreAfterArrears(context, id));
    }

    private static Consumer<Subscription> restarted(int anchorDay, LocalDate nextServiceStart) {
        return subscription -> {
            assertThat(subscription.status()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(subscription.anchorDay()).isEqualTo(anchorDay);
            assertThat(subscription.nextServiceStart()).isEqualTo(nextServiceStart);
        };
    }

    private void arrears(SubscriptionId id) {
        data.receivable(new CycleId(jdbc.sql("SELECT id FROM billing_cycles WHERE subscription_id = ?").param(id.value())
                .query(java.util.UUID.class).single()), Money.won(10_000));
    }

    private String receivables() {
        return jdbc.sql("SELECT string_agg(r::text, ';') FROM receivables r").query(String.class).single();
    }
}
