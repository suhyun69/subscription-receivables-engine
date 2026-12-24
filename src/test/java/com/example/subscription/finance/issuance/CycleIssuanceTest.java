package com.example.subscription.finance.issuance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.billing.application.CycleService;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.issuance.RecordedSchedule.Call;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.subscription.application.ChangeStatus;
import com.example.subscription.subscription.application.ChangeType;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class CycleIssuanceTest extends IssuanceTestSupport {

    @Autowired
    CycleService cycles;

    @Test
    void 회차가_시작하면_청구와_채권과_회수_일정이_함께_생긴다() {
        SubscriptionId id = start();
        issuance.issueDue();

        var cycle = finalized(id).getFirst();
        assertThat(cycle.plan().period().start()).isEqualTo(JOINED);
        assertThat(cycle.plan().period().end()).isEqualTo(NEXT);
        assertThat(original(cycle).amount()).isEqualTo(Money.won(10_000));
        var receivable = receivable(id, 1);
        assertThat(receivable.balance()).isEqualTo(Money.won(10_000));
        assertThat(receivable.dueDate()).isEqualTo(JOINED.plusDays(7)).isEqualTo(cycle.plan().dueDate());
        assertThat(receivables.movements(receivable.id())).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.ORIGIN);
            assertThat(movement.invoiceId()).isEqualTo(original(cycle).id());
        });
        assertThat(schedule.calls()).containsExactly(new Call("open", receivable.id(), JOINED));
        assertThat(payload("RECEIVABLE_OPENED")).containsEntry("amount", "10000").containsEntry("balance", "10000");
        assertThat(events("INVOICE_ISSUED")).isEqualTo(1);
        assertThat(subscriptions.get(id).nextCycleNumber()).isEqualTo(2);
        assertThat(subscriptions.get(id).nextServiceStart()).isEqualTo(NEXT);

        issueOn(NEXT.minusDays(1));
        assertThat(finalized(id)).hasSize(1);
    }

    @Test
    @TlaInvariant("R03.R03_02_OneOriginal")
    void UAT_06_같은_회차의_확정을_반복해도_원본과_채권은_하나다() {
        SubscriptionId id = start();
        Subscription seen = subscriptions.get(id);
        var first = issuance.issue(seen);
        // 저장은 됐지만 응답을 받지 못해 다시 요청한다.
        assertThat(issuance.issue(seen)).isEqualTo(first);
        issuance.issueDue();
        issuance.issueDue();

        assertThat(original(finalized(id).getFirst()).id()).isEqualTo(first.invoiceId());
        assertThat(count("invoices", "true")).isEqualTo(1);
        assertThat(count("receivables", "true")).isEqualTo(1);
        assertThat(receivable(id, 1).balance()).isEqualTo(Money.won(10_000));
        assertThat(schedule.calls()).hasSize(1);
    }

    /** 잘못된 설계 skiptotoday와 duefromstart의 순서다. */
    @Test
    @TlaInvariant({"R02.R02_10_NoGapNoDuplicate", "R02.R02_10_CatchesUp", "R02.R02_10_DueNotBeforeIssue"})
    void R02_10_오래_멈췄다_살아나면_밀린_회차를_빠짐없이_확정하고_기한은_확정일부터_센다() {
        clock.moveTo(LocalDate.of(2026, 1, 31));
        SubscriptionId id = start();
        LocalDate today = LocalDate.of(2026, 4, 5);
        issueOn(today);

        var issued = finalized(id);
        assertThat(issued).extracting(cycle -> cycle.plan().cycleNumber()).containsExactly(1, 2, 3);
        assertThat(issued).extracting(cycle -> cycle.plan().period().start()).containsExactly(
                LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 28), LocalDate.of(2026, 3, 31));
        for (int i = 1; i < issued.size(); i++) {
            assertThat(issued.get(i).plan().period().start()).isEqualTo(issued.get(i - 1).plan().period().end());
        }
        assertThat(issued).allSatisfy(cycle -> {
            assertThat(cycle.finalizedOn()).isEqualTo(today);
            assertThat(cycle.plan().dueDate()).isEqualTo(today.plusDays(7));
            assertThat(original(cycle).amount()).isEqualTo(Money.won(10_000));
            assertThat(receivables.findByCycle(cycle.id()).orElseThrow().dueDate()).isEqualTo(today.plusDays(7));
        });
        // 지난 자동결제 예정일은 오늘로 바뀐다.
        assertThat(schedule.calls()).extracting(Call::date).containsExactly(today, today, today);
        // 지급 의무가 생긴 날은 회차의 시작일이다(Q01).
        assertThat(jdbc.sql("SELECT occurred_on FROM receivable_movements ORDER BY occurred_on").query(LocalDate.class).list())
                .containsExactly(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 28), LocalDate.of(2026, 3, 31));

        issuance.issueDue();
        assertThat(finalized(id)).hasSize(3);
        issueOn(LocalDate.of(2026, 4, 30));
        assertThat(finalized(id)).hasSize(4);
    }

    /** 잘못된 설계 invoicefirst의 순서다. */
    @Test
    @TlaInvariant("R01.R01_04_AppliedBeforeInvoice")
    void R01_04_밀린_회차마다_그_회차까지의_변경만_적용하고_확정한다() {
        SubscriptionId id = start();
        ScheduledChange plan = reserve(id, ChangeType.PLAN, cheap, null);
        assertThat(plan.effectiveDate()).isEqualTo(NEXT);
        issueOn(LocalDate.of(2026, 5, 5));

        assertThat(finalized(id)).extracting(cycle -> original(cycle).amount())
                .containsExactly(Money.won(10_000), Money.won(6_000), Money.won(6_000));
    }

    @Test
    void 정지할_날이_지났어도_그_전의_밀린_회차는_확정하고_그_뒤는_확정하지_않는다() {
        SubscriptionId id = start();
        reserve(id, ChangeType.PAUSE, null, null);
        issueOn(LocalDate.of(2026, 5, 5));
        assertThat(finalized(id)).hasSize(1);
        assertThat(subscriptions.get(id).status()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    @Test
    @TlaInvariant({"R01.R01_04_AppliedBeforeInvoice", "R02.R02_10_CatchesUp"})
    void R02_10_보류된_변경이_있으면_확정하지_않고_다시_확인받은_뒤_밀린_회차를_바뀐_조건으로_확정한다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        assertThat(finalized(id)).hasSize(1);
        issueOn(LocalDate.of(2026, 4, 20));
        assertThat(finalized(id)).hasSize(1);
        assertThat(count("receivables", "true")).isEqualTo(1);

        changes.reconfirm(id, held.id(), changes.previewHeld(id, held.id(), self).digest(), "다시 확인", null, key(), self);
        issuance.issueDue();

        var issued = finalized(id);
        assertThat(issued).extracting(cycle -> cycle.plan().period().start())
                .containsExactly(JOINED, NEXT, LocalDate.of(2026, 4, 15));
        // 4/2~4/15의 13일을 3/15~4/15의 31일로 나눈 보정 회차다.
        assertThat(original(issued.get(1)).amount()).isEqualTo(Money.won(4_194));
        assertThat(original(issued.get(2)).amount()).isEqualTo(Money.won(10_000));
        assertThat(issued.get(1).plan().dueDate()).isEqualTo(LocalDate.of(2026, 4, 27));
    }

    @Test
    void 보류된_변경을_취소하면_밀린_회차를_이전_조건으로_확정한다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        changes.withdraw(id, held.id(), "고객과 확인함", key(), OPERATOR);
        issuance.issueDue();
        assertThat(finalized(id)).hasSize(2);
        assertThat(finalized(id).get(1).plan().period().end()).isEqualTo(LocalDate.of(2026, 5, 2));
        assertThat(original(finalized(id).get(1)).amount()).isEqualTo(Money.won(10_000));
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedBeforeInvoice")
    void R01_04_확정하기로_판단한_뒤에_변경이나_정지가_생기면_확정하지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        clock.moveTo(NEXT);
        Subscription seen = subscriptions.get(id);
        ScheduledChange anchor = reserve(id, ChangeType.ANCHOR_DAY, null, 15);
        assertThat(anchor.effectiveDate()).isEqualTo(NEXT);
        assertThatThrownBy(() -> issuance.issue(seen)).satisfies(is(ErrorCode.VERSION_CONFLICT));
        changes.withdraw(id, anchor.id(), "취소", key(), self);
        service.suspend(id, "이용 제한", key(), OPERATOR);
        assertThatThrownBy(() -> issuance.issue(seen)).satisfies(is(ErrorCode.VERSION_CONFLICT));
        assertThat(finalized(id)).hasSize(1);
    }

    @Test
    void 일시정지나_이용정지_중인_구독도_해지일에_해지된다() {
        SubscriptionId paused = startedWithFirstCycle();
        reserve(paused, ChangeType.PAUSE, null, null);
        SubscriptionId suspended = startedWithFirstCycle();
        service.suspend(suspended, "이용 제한", key(), OPERATOR);
        assertThat(reserve(suspended, ChangeType.CANCEL, null, null).effectiveDate()).isEqualTo(NEXT);

        issueOn(NEXT.minusDays(1));
        assertThat(subscriptions.get(suspended).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        issueOn(NEXT);
        assertThat(subscriptions.get(suspended).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(subscriptions.get(paused).status()).isEqualTo(SubscriptionStatus.PAUSED);

        LocalDate cancelOn = reserve(paused, ChangeType.CANCEL, null, null).effectiveDate();
        issueOn(cancelOn);
        assertThat(subscriptions.get(paused).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(count("invoices", "true")).isEqualTo(2);
    }

    @Test
    void 금액이_0원인_회차는_확정하지만_원장_기록과_회수_일정이_없고_할인_회차로_센다() {
        SubscriptionId id = start(customer, data.policy("DISCOUNT", "{\"percent\": 100, \"fixedAmount\": {\"amount\": 0}, \"cycles\": 1}"));
        issuance.issueDue();
        var receivable = receivable(id, 1);
        assertThat(receivable.state()).isEqualTo(CollectionState.ZERO_CHARGE);
        assertThat(receivables.movements(receivable.id())).isEmpty();
        assertThat(schedule.calls()).isEmpty();
        assertThat(events("RECEIVABLE_SETTLED")).isZero();

        issueOn(NEXT);
        assertThat(finalized(id)).extracting(cycle -> cycle.discountOrdinal()).containsExactly(1, 2);
        assertThat(receivable(id, 2).balance()).isEqualTo(Money.won(10_000));
    }

    /** 확정을 저장하는 도중에 죽는 경우다. 원본을 넣은 뒤에 실패하게 한다. */
    @Test
    @TlaInvariant("R03.R03_02_OneOriginal")
    void R03_02_확정하는_도중에_실패하면_아무것도_남지_않고_다른_구독은_확정된다() throws Exception {
        SubscriptionId first = brokenSubscription();
        SubscriptionId second = brokenSubscription();
        clock.moveTo(JOINED.plusDays(1));
        SubscriptionId healthy = start(CustomerId.newId(), null);
        long audits = count("audit_logs", "true");

        // 실패한 구독이 목록의 앞자리를 모두 차지해도 뒤의 구독까지 간다.
        issuance.issueDue(1);

        assertThat(finalized(healthy)).hasSize(1);
        for (SubscriptionId broken : List.of(first, second)) {
            assertThat(finalized(broken)).isEmpty();
            assertThat(subscriptions.get(broken).nextCycleNumber()).isEqualTo(1);
        }
        assertThat(count("invoices", "true")).isEqualTo(1);
        assertThat(count("financial_operations", "type = 'FINALIZE_CYCLE'")).isEqualTo(1);
        assertThat(events("INVOICE_ISSUED")).isEqualTo(1);
        assertThat(count("audit_logs", "operation_id NOT IN (SELECT id FROM financial_operations WHERE type = 'FINALIZE_CYCLE')"))
                .isEqualTo(audits);

        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            statement.execute("DELETE FROM receivables WHERE last_seq = 0");
        }
        issuance.issueDue(1);
        assertThat(original(finalized(first).getFirst()).amount()).isEqualTo(Money.won(10_000));
        assertThat(original(finalized(second).getFirst()).amount()).isEqualTo(Money.won(10_000));
    }

    @Test
    void 마감된_달의_회차를_늦게_확정하면_다음_열린_날짜에_귀속하고_발생일을_남긴다() {
        clock.moveTo(LocalDate.of(2026, 2, 20));
        SubscriptionId id = start();
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            statement.execute("UPDATE posting_gate SET closed_through = DATE '2026-02-28'");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        issueOn(LocalDate.of(2026, 3, 3));
        Movement origin = receivables.movements(receivable(id, 1).id()).getFirst();
        assertThat(origin.occurredOn()).isEqualTo(LocalDate.of(2026, 2, 20));
        assertThat(origin.postingDate()).isEqualTo(LocalDate.of(2026, 3, 1));
    }

    /** 채권 행이 이미 있어서, 청구서를 저장한 뒤 채권을 만들 때 실패하는 구독. */
    private SubscriptionId brokenSubscription() {
        SubscriptionId id = start(CustomerId.newId(), null);
        CycleId planned = cycles.planNext(id, key(), OPERATOR).id();
        data.receivable(planned, Money.won(10_000));
        return id;
    }

    /** 앞서 예약한 요금제 변경이 취소돼 확인한 금액이 달라진 기준일 변경. 적용일은 4월 2일이다. */
    private ScheduledChange heldAnchorChange(SubscriptionId id) {
        ScheduledChange plan = reserve(id, ChangeType.PLAN, cheap, null);
        ScheduledChange anchor = reserve(id, ChangeType.ANCHOR_DAY, null, 15);
        changes.withdraw(id, plan.id(), "취소", key(), self);
        issueOn(NEXT);
        assertThat(changes.held(10, OPERATOR)).singleElement().satisfies(held -> {
            assertThat(held.id()).isEqualTo(anchor.id());
            assertThat(held.status()).isEqualTo(ChangeStatus.HELD);
        });
        return anchor;
    }
}
