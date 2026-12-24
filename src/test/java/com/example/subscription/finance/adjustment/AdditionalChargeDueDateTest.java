package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.util.Set;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.issuance.ImmediateUpgrade;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeRequest;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.subscription.application.ChangeRequest;
import com.example.subscription.subscription.application.ChangeService;
import com.example.subscription.subscription.application.ChangeTiming;
import com.example.subscription.subscription.application.ChangeType;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

/** 감액 정정과 추가 청구 뒤의 납부기한과 자동결제(Q42). 채권의 기한은 3월 9일이다. */
@IntegrationTest
class AdditionalChargeDueDateTest extends AdjustmentFixture {

    private static final LocalDate LATE = START.plusDays(12);

    @Autowired
    ImmediateUpgrade upgrades;
    @Autowired
    ChangeService changes;

    /** 같은 상황에서 업그레이드, 추가 청구, 감액 정정의 기한과 자동결제 예정일이 모두 같다. */
    @ParameterizedTest
    @CsvSource({
            "2026-03-05, 10000, 2026-03-09", "2026-03-05, 0, 2026-03-09",
            "2026-03-09, 10000, 2026-03-09", "2026-03-09, 0, 2026-03-09",
            "2026-03-10, 10000, 2026-03-17", "2026-03-10, 9999, 2026-03-09", "2026-03-10, 0, 2026-03-09",
            "2026-03-20, 10000, 2026-03-27", "2026-03-20, 0, 2026-03-09"})
    void Q42_납부기한과_자동결제가_업그레이드의_추가_청구와_같다(LocalDate today, long paid, LocalDate expected) {
        ReceivableId upgraded = issued(10_000);
        ReceivableId charged = issued(10_000);
        ReceivableId corrected = issued(11_000);
        MovementId credit = credited(corrected, 1_000);
        for (ReceivableId id : new ReceivableId[] {upgraded, charged, corrected}) {
            if (paid > 0) {
                paid(id, paid, paid);
            }
        }
        clock.moveTo(today);

        upgrade(upgraded);
        done(addCharge(charged, 1_000));
        done(reverseCredit(corrected, credit, 1_000));

        for (ReceivableId id : new ReceivableId[] {upgraded, charged, corrected}) {
            Receivable receivable = receivables.get(id);
            assertThat(receivable.dueDate()).isEqualTo(expected);
            assertThat(receivable.overdueOn(today)).isEqualTo(today.isAfter(expected));
            assertThat(documents(id).getLast().dueDate()).isEqualTo(expected);
            verifyReopened(id, today);
        }
    }

    @Test
    @TlaInvariant("R04.R04_05_OverdueByDueDate")
    void R04_05_연체_중에_추가로_청구해도_연체가_풀리지_않는다() {
        ReceivableId id = issued(10_000);
        clock.moveTo(LATE);
        assertThat(receivables.get(id).overdueOn(LATE)).isTrue();
        done(addCharge(id, 2_000));
        assertThat(receivables.get(id).overdueOn(LATE)).isTrue();
        assertThat(receivables.get(id).dueDate()).isEqualTo(DUE);
    }

    /** 승인자가 본 기한은 그날 실행할 때의 것이다. 금액이 그대로면 승인은 유효하고, 7일은 실행한 날부터 센다. */
    @Test
    void 승인한_뒤_날짜가_지나면_기한은_실행한_날로_다시_정한다() {
        ReceivableId id = issued(10_000);
        paid(id, 10_000, 10_000);
        clock.moveTo(DUE);
        Approval approved = approve(addCharge(id, 2_000));
        assertThat(requests.effect(approved.id(), LEE).dueDate()).isEqualTo(DUE);

        clock.moveTo(LATE);
        assertThat(requests.effect(approved.id(), LEE).dueDate()).isEqualTo(LATE.plusDays(7));
        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(receivables.get(id).dueDate()).isEqualTo(LATE.plusDays(7));
        verifyReopened(id, LATE);
    }

    @Test
    void 회수_일정이_없던_영원_회차에_추가로_청구해도_그_회차의_회수_정책으로_예약한다() {
        ReceivableId id = issued(0);
        clock.moveTo(LATE);
        done(addCharge(id, 2_000));
        assertAmounts(id, 2_000, 0, 0);
        assertThat(receivables.get(id).dueDate()).isEqualTo(LATE.plusDays(7));
        verifyReopened(id, LATE);
    }

    private void upgrade(ReceivableId id) {
        var subscription = receivables.get(id).subscriptionId();
        var self = new Actor("customer", Set.of(Role.CUSTOMER), customer);
        var plan = data.planVersion(Money.won(12_000));
        String digest = changes.preview(subscription, new ChangeRequest(ChangeType.PLAN, ChangeTiming.IMMEDIATE, plan, null), self)
                .digest();
        upgrades.upgrade(subscription, new UpgradeRequest(plan, digest, null), "올리기", key(), self);
    }

    private void verifyReopened(ReceivableId id, LocalDate date) {
        var policy = subscriptions.termOn(receivables.get(id).subscriptionId(), START).dunningPolicyId();
        verify(collection).reopen(any(), eq(id), eq(customer), eq(policy), eq(date));
    }
}
