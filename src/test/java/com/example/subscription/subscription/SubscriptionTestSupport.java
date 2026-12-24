package com.example.subscription.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.ServicePeriod;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.subscription.application.ChangeRequest;
import com.example.subscription.subscription.application.ChangeStatus;
import com.example.subscription.subscription.application.ChangeService;
import com.example.subscription.subscription.application.ChangeService.ConfirmedChange;
import com.example.subscription.subscription.application.ChangeTiming;
import com.example.subscription.subscription.application.ChangeType;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.subscription.application.SubscriptionService;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.testing.FakePorts.FakeBillingQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 월 10,000원 요금제와 정책을 두고 2026년 3월 2일에 시작한다. */
@IntegrationTest
abstract class SubscriptionTestSupport {

    static final Actor OPERATOR = new Actor("kim", Set.of(Role.SUBSCRIPTION_OPERATOR), null);
    static final LocalDate JOINED = LocalDate.of(2026, 3, 2);
    static final LocalDate NEXT = LocalDate.of(2026, 4, 2);

    final CustomerId customer = CustomerId.newId();
    final Actor self = new Actor("customer", Set.of(Role.CUSTOMER), customer);

    @Autowired
    SubscriptionService service;
    @Autowired
    ChangeService changes;
    @Autowired
    SubscriptionQueries queries;
    @Autowired
    SubscriptionCommands commands;
    @Autowired
    Operations operations;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;
    @Autowired
    ObjectProvider<FakeBillingQueries> fakeBilling;

    PlanVersionId basic;
    PolicyVersionId billingPolicy;
    PolicyVersionId dunningPolicy;

    @BeforeEach
    void policies() {
        basic = data.planVersion(Money.won(10_000));
        billingPolicy = data.policy("BILLING", "{\"dueAfterDays\": 7}");
        dunningPolicy = data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}");
    }

    Subscription start(PlanVersionId plan) {
        return service.start(new NewSubscription(customer, plan, billingPolicy, null, dunningPolicy), "가입", key(), OPERATOR);
    }

    /** 첫 회차 3/2~4/2가 확정된 구독. */
    SubscriptionId startedWithFirstCycle() {
        SubscriptionId id = start(basic).id();
        finalizeCycle(id, NEXT);
        return id;
    }

    /** 다음 회차를 확정한 것처럼 만든다. 청구 문서와 채권은 없다. */
    CycleId finalizeCycle(SubscriptionId id, LocalDate end) {
        Subscription subscription = queries.get(id);
        LocalDate start = subscription.nextServiceStart();
        int number = subscription.nextCycleNumber();
        CycleId cycle = data.finalizedCycle(id, number, start, end);
        var period = new ServicePeriod(start, end);
        fakeBilling.ifAvailable(billing -> billing.add(new BillingCycle(cycle, id,
                new CyclePlan(number, period, period, false, start, start.plusDays(7), start), null, start, 0)));
        inOperation(OperationType.FINALIZE_CYCLE, OPERATOR, context -> commands.advanceCycle(context, id, number, end));
        clock.advance(Duration.ofSeconds(1));
        return cycle;
    }

    /** 다른 모듈의 거래에서 부른다. */
    void inOperation(OperationType type, Actor actor, Consumer<OperationContext> work) {
        operations.execute(new OperationCommand(type, key(), Map.of(), actor, customer, null, "사유"), Void.class, context -> {
            work.accept(context);
            context.audit(new AuditEntry("TEST", "Test", UUID.randomUUID(), null, null, context.today()));
            return null;
        });
    }

    static ChangeRequest plan(PlanVersionId version) {
        return new ChangeRequest(ChangeType.PLAN, ChangeTiming.NEXT_CYCLE, version, null);
    }

    static ChangeRequest upgradeNow(PlanVersionId version) {
        return new ChangeRequest(ChangeType.PLAN, ChangeTiming.IMMEDIATE, version, null);
    }

    static ChangeRequest anchor(int day) {
        return new ChangeRequest(ChangeType.ANCHOR_DAY, ChangeTiming.NEXT_CYCLE, null, day);
    }

    static ChangeRequest pause() {
        return new ChangeRequest(ChangeType.PAUSE, ChangeTiming.NEXT_CYCLE, null, null);
    }

    static ChangeRequest cancel() {
        return new ChangeRequest(ChangeType.CANCEL, ChangeTiming.NEXT_CYCLE, null, null);
    }

    static ChangeRequest resume() {
        return new ChangeRequest(ChangeType.RESUME, ChangeTiming.IMMEDIATE, null, null);
    }

    /** 예상 결과를 확인하고 바로 예약한다. */
    ScheduledChange schedule(SubscriptionId id, ChangeRequest request) {
        var change = changes.schedule(id, confirmed(id, request), key(), self);
        clock.advance(Duration.ofSeconds(1));
        return change;
    }

    ScheduledChange resumeNow(SubscriptionId id) {
        return changes.resume(id, confirmed(id, resume()), key(), self);
    }

    ConfirmedChange confirmed(SubscriptionId id, ChangeRequest request) {
        return new ConfirmedChange(request, changes.preview(id, request, self).digest(), "고객 요청", null);
    }

    /** 그날이 돼서 회차를 확정하기 직전에 적용한다. */
    void applyOn(SubscriptionId id, LocalDate date) {
        clock.moveTo(date);
        changes.applyDue(id, date);
    }

    /** 앞서 예약한 요금제 변경이 취소돼 확인한 금액이 달라진 기준일 변경. 적용일은 4월 2일이다. */
    ScheduledChange heldAnchorChange(SubscriptionId id) {
        ScheduledChange plan = schedule(id, plan(data.planVersion(Money.won(6_000))));
        ScheduledChange anchor = schedule(id, anchor(15));
        changes.withdraw(id, plan.id(), "취소", key(), self);
        applyOn(id, NEXT);
        assertThat(find(anchor).status()).isEqualTo(ChangeStatus.HELD);
        return anchor;
    }

    ScheduledChange find(ScheduledChange change) {
        return changes.changesOf(change.subscriptionId(), OPERATOR).stream()
                .filter(found -> found.id().equals(change.id())).findFirst().orElseThrow();
    }

    long count(String table, String condition, Object... params) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + condition).params(params).query(Long.class).single();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
