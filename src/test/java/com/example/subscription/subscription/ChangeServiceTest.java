package com.example.subscription.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.subscription.application.ChangeRequest;
import com.example.subscription.subscription.application.ChangeService.ConfirmedChange;
import com.example.subscription.subscription.application.ChangeStatus;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionCommands.AppliedUpgrade;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ChangeServiceTest extends SubscriptionTestSupport {

    @Autowired
    CatalogQueries catalog;

    PlanVersionId cheap;
    PlanVersionId premium;

    @BeforeEach
    void plans() {
        cheap = data.planVersion(Money.won(6_000));
        premium = data.planVersion(Money.won(12_000));
    }

    @Test
    void 요금제를_예약하면_다음_회차부터_새_금액이고_지금_조건은_그대로다() {
        SubscriptionId id = startedWithFirstCycle();
        var preview = changes.preview(id, plan(cheap), self).preview();
        assertThat(preview.effectiveDate()).isEqualTo(NEXT);
        assertThat(preview.cycle().period().start()).isEqualTo(NEXT);
        assertThat(preview.amount()).isEqualTo(Money.won(6_000));
        assertThat(preview.dueDate()).isEqualTo(NEXT.plusDays(7));

        ScheduledChange change = schedule(id, plan(cheap));
        assertThat(queries.termOn(id, JOINED).planVersionId()).isEqualTo(basic);
        assertThat(queries.hasUnappliedChange(id, NEXT.minusDays(1))).isFalse();

        applyOn(id, NEXT);

        assertThat(find(change).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(queries.termOn(id, NEXT).planVersionId()).isEqualTo(cheap);
        assertThat(queries.termOn(id, NEXT.minusDays(1)).planVersionId()).isEqualTo(basic);
        // 줄어든 금액은 다음 회차 반영으로 한 번 기록된다(R02-05).
        assertThat(jdbc.sql("SELECT kind || ':' || amount FROM plan_change_settlements").query(String.class).list())
                .containsExactly("NEXT_CYCLE:-4000");
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_취소한_예약은_적용되지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange change = schedule(id, plan(cheap));
        assertThat(changes.withdraw(id, change.id(), "마음이 바뀜", key(), self).status()).isEqualTo(ChangeStatus.WITHDRAWN);

        applyOn(id, NEXT);

        assertThat(queries.termOn(id, NEXT).planVersionId()).isEqualTo(basic);
        assertThatThrownBy(() -> changes.withdraw(id, change.id(), "다시", key(), self)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_적용일_전에는_적용하지_않고_적용일에_한_번만_적용한다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange change = schedule(id, plan(cheap));
        applyOn(id, NEXT.minusDays(1));
        // 날짜를 앞당겨 불러도 오늘까지만 적용한다.
        changes.applyDue(id, NEXT);
        assertThat(find(change).status()).isEqualTo(ChangeStatus.SCHEDULED);

        applyOn(id, NEXT);
        changes.applyDue(id, NEXT);

        assertThat(count("subscription_terms", "change_id = ?", change.id().value())).isEqualTo(1);
        assertThat(count("audit_logs", "action = 'PLAN_CHANGED'")).isEqualTo(1);
        assertThatThrownBy(() -> changes.withdraw(id, change.id(), "취소", key(), self)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedBeforeInvoice")
    void R01_04_적용할_변경이_남았으면_회차를_확정하기_전에_알_수_있다() {
        SubscriptionId id = startedWithFirstCycle();
        schedule(id, plan(cheap));
        clock.moveTo(NEXT);
        assertThat(queries.hasUnappliedChange(id, NEXT)).isTrue();
        changes.applyDue(id, NEXT);
        assertThat(queries.hasUnappliedChange(id, NEXT)).isFalse();
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedBeforeInvoice")
    void R01_04_회차가_밀렸으면_뒤_회차의_변경을_먼저_적용하지_않는다() {
        SubscriptionId id = start(basic).id();
        ScheduledChange change = schedule(id, pause());
        assertThat(change.effectiveDate()).isEqualTo(NEXT);

        // 첫 회차를 확정하지 못한 채 다음 달이 됐다. 정지를 먼저 적용하면 첫 회차가 빠진다.
        applyOn(id, NEXT.plusDays(3));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(queries.hasUnappliedChange(id, JOINED)).isFalse();

        finalizeCycle(id, NEXT);
        changes.applyDue(id, NEXT);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    @Test
    @TlaInvariant("R01.R01_06_AppliedAsPreviewed")
    void R01_06_확인한_뒤_예상_결과가_달라졌으면_예약하지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        ConfirmedChange confirmed = confirmed(id, anchor(15));
        schedule(id, plan(cheap));
        assertThatThrownBy(() -> changes.schedule(id, confirmed, key(), self)).satisfies(is(ErrorCode.PREVIEW_STALE));
        assertThat(changes.changesOf(id, self)).hasSize(1);
    }

    @Test
    @TlaInvariant("R01.R01_06_AppliedAsPreviewed")
    void R01_06_예약한_뒤_예상_결과가_달라졌으면_적용하지_않고_담당자를_기다린다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange first = schedule(id, plan(cheap));
        // 기준일 변경은 앞서 예약한 6,000원을 보고 확인했다. 앞의 예약을 취소하면 10,000원이 된다.
        ScheduledChange second = schedule(id, anchor(15));
        assertThat(second.preview().after().planVersionId()).isEqualTo(cheap);
        changes.withdraw(id, first.id(), "취소", key(), self);

        applyOn(id, NEXT);

        ScheduledChange held = find(second);
        assertThat(held.status()).isEqualTo(ChangeStatus.HELD);
        assertThat(held.heldReason()).isNotBlank();
        assertThat(queries.get(id).anchorDay()).isEqualTo(2);
        assertThat(count("outbox_events", "type = 'CHANGE_HELD'")).isEqualTo(1);
    }

    @Test
    void 먼저_예약한_변경을_보고_확인한_변경은_차례로_모두_적용된다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange first = schedule(id, anchor(15));
        ScheduledChange second = schedule(id, plan(cheap));
        applyOn(id, NEXT);
        assertThat(find(first).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(find(second).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(queries.get(id).anchorDay()).isEqualTo(15);
        assertThat(queries.termOn(id, NEXT).planVersionId()).isEqualTo(cheap);
    }

    @Test
    void 보류된_변경이_있으면_청구_대상에서_빠지고_담당자가_취소하면_다시_들어온다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);

        assertThat(changes.held(10, OPERATOR)).extracting(ScheduledChange::id).containsExactly(held.id());
        assertThat(queries.hasUnappliedChange(id, NEXT)).isTrue();
        assertThat(queries.findDueForBilling(NEXT, 10)).isEmpty();
        // 다시 불러도 저절로 적용되지 않는다.
        changes.applyDue(id, NEXT);
        assertThat(find(held).status()).isEqualTo(ChangeStatus.HELD);
        assertThatThrownBy(() -> changes.held(10, self)).satisfies(is(ErrorCode.FORBIDDEN));

        changes.withdraw(id, held.id(), "고객과 확인함", key(), OPERATOR);

        assertThat(changes.held(10, OPERATOR)).isEmpty();
        assertThat(queries.hasUnappliedChange(id, NEXT)).isFalse();
        assertThat(queries.findDueForBilling(NEXT, 10)).extracting(Subscription::id).containsExactly(id);
    }

    /** 잘못된 설계 forceheld: 담당자가 다시 확인받지 않고 보류된 변경을 적용한다. */
    @Test
    @TlaInvariant({"R01.R01_06_AppliedAsPreviewed", "R01.R01_04_AppliedBeforeInvoice"})
    void R01_06_보류된_변경은_새_결과를_다시_확인받아야_적용되고_적용일은_원래대로다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        clock.moveTo(LocalDate.of(2026, 4, 5));
        changes.applyDue(id, NEXT);
        assertThat(find(held).status()).isEqualTo(ChangeStatus.HELD);

        // 처음 확인한 결과로는 안 된다. 그 값은 이미 달라졌다.
        assertThatThrownBy(() -> reconfirm(id, held, held.previewDigest(), null, self)).satisfies(is(ErrorCode.PREVIEW_STALE));
        var now = changes.previewHeld(id, held.id(), self);
        assertThat(now.preview().effectiveDate()).isEqualTo(NEXT);
        ScheduledChange applied = reconfirm(id, held, now.digest(), null, self);

        assertThat(applied.status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(applied.effectiveDate()).isEqualTo(NEXT);
        assertThat(applied.previewDigest()).isEqualTo(now.digest());
        assertThat(applied.heldReason()).isNull();
        // 밀린 4월 2일 회차부터 바뀐 조건으로 확정할 수 있다.
        assertThat(queries.get(id).anchorDay()).isEqualTo(15);
        assertThat(queries.hasUnappliedChange(id, NEXT)).isFalse();
        assertThat(queries.findDueForBilling(NEXT, 10)).extracting(Subscription::nextServiceStart).containsExactly(NEXT);
        assertThat(jdbc.sql("SELECT effective_date FROM audit_logs WHERE action = 'ANCHOR_DAY_CHANGED'")
                .query(LocalDate.class).single()).isEqualTo(NEXT);
        assertThat(count("audit_logs", "action = 'CHANGE_RECONFIRMED' AND before_value ->> 'status' = 'HELD'")).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R01.R01_06_AppliedAsPreviewed")
    void R01_06_다시_확인받은_뒤에_또_달라지면_다시_보류하고_몇_번이든_다시_확인받을_수_있다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        // 다시 확인받은 직후 처리가 멈추고 그 사이에 결과가 달라진 상태.
        jdbc.sql("UPDATE scheduled_changes SET status = 'SCHEDULED', held_reason = NULL WHERE id = ?").param(held.id().value()).update();
        changes.applyDue(id, NEXT);
        assertThat(find(held).status()).isEqualTo(ChangeStatus.HELD);
        assertThat(queries.get(id).anchorDay()).isEqualTo(2);

        String digest = changes.previewHeld(id, held.id(), self).digest();
        assertThat(reconfirm(id, held, digest, null, self).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(count("audit_logs", "action = 'CHANGE_HELD'")).isEqualTo(2);
    }

    @Test
    void 운영자가_보류된_요금제_변경을_처리하려면_다시_확인받은_증빙이_있어야_한다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange anchor = schedule(id, anchor(15));
        ScheduledChange held = schedule(id, plan(cheap));
        changes.withdraw(id, anchor.id(), "취소", key(), self);
        applyOn(id, NEXT);
        assertThat(find(held).status()).isEqualTo(ChangeStatus.HELD);

        String digest = changes.previewHeld(id, held.id(), OPERATOR).digest();
        assertThatThrownBy(() -> reconfirm(id, held, digest, null, OPERATOR)).satisfies(is(ErrorCode.INVALID_REQUEST));
        ScheduledChange applied = reconfirm(id, held, digest, "call-7", OPERATOR);
        assertThat(applied.status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(applied.consentRef()).isEqualTo("call-7");
        assertThat(queries.termOn(id, NEXT).planVersionId()).isEqualTo(cheap);
        assertThat(count("plan_change_settlements", "change_id = ?", held.id().value())).isEqualTo(1);
    }

    @Test
    void 보류되지_않았거나_끝난_변경과_이용_중이_아닌_구독의_변경은_다시_확인받을_수_없다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        String digest = changes.previewHeld(id, held.id(), self).digest();
        var stranger = new Actor("other", Set.of(Role.CUSTOMER), com.example.subscription.common.id.CustomerId.newId());
        assertThatThrownBy(() -> reconfirm(id, held, digest, null, stranger)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> changes.previewHeld(id, held.id(), stranger)).satisfies(is(ErrorCode.NOT_FOUND));

        service.suspend(id, "제한", key(), OPERATOR);
        assertThatThrownBy(() -> reconfirm(id, held, digest, null, self)).satisfies(is(ErrorCode.INVALID_STATE));
        changes.withdraw(id, held.id(), "취소", key(), self);
        assertThatThrownBy(() -> reconfirm(id, held, digest, null, self)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(queries.get(id).anchorDay()).isEqualTo(2);
    }

    @Test
    void 같은_날의_해지는_요금제_변경보다_먼저_적용된다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange plan = schedule(id, plan(cheap));
        ScheduledChange cancel = schedule(id, cancel());
        applyOn(id, NEXT);
        assertThat(find(cancel).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(find(plan).status()).isEqualTo(ChangeStatus.HELD);
        assertThat(queries.termOn(id, NEXT).planVersionId()).isEqualTo(basic);
    }

    @Test
    void 같은_종류나_함께_적용할_수_없는_변경은_예약할_수_없다() {
        SubscriptionId id = startedWithFirstCycle();
        schedule(id, plan(cheap));
        assertThatThrownBy(() -> changes.preview(id, plan(premium), self)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> changes.preview(id, upgradeNow(premium), self)).satisfies(is(ErrorCode.INVALID_STATE));
        schedule(id, cancel());
        assertThatThrownBy(() -> changes.preview(id, anchor(15), self)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> changes.preview(id, pause(), self)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    void 바뀌는_내용이_없거나_맞지_않는_요청은_거부한다() {
        SubscriptionId id = startedWithFirstCycle();
        assertThatThrownBy(() -> changes.preview(id, plan(basic), self)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> changes.preview(id, anchor(2), self)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> anchor(32)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> plan(null)).satisfies(is(ErrorCode.INVALID_REQUEST));
        var noReason = new ConfirmedChange(cancel(), changes.preview(id, cancel(), self).digest(), " ", null);
        assertThatThrownBy(() -> changes.schedule(id, noReason, key(), self)).satisfies(is(ErrorCode.INVALID_REQUEST));
        // 즉시 업그레이드는 추가 청구 없이 적용할 수 없다.
        var upgrade = new ConfirmedChange(upgradeNow(premium), "digest", "올리기", null);
        assertThatThrownBy(() -> changes.schedule(id, upgrade, key(), self)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    @Test
    void 해지는_현재_회차가_끝날_때_되고_그_전에는_취소할_수_있다() {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange first = schedule(id, cancel());
        assertThat(first.effectiveDate()).isEqualTo(NEXT);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.ACTIVE);
        changes.withdraw(id, first.id(), "계속 이용", key(), self);
        applyOn(id, NEXT);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.ACTIVE);
        finalizeCycle(id, NEXT.plusMonths(1));

        schedule(id, cancel());
        applyOn(id, NEXT.plusMonths(1));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
        assertThat(service.details(id, self).entitled()).isFalse();
    }

    @Test
    void 일시정지는_다음_회차부터이고_재개한_날이_새_기준일이다() {
        SubscriptionId id = startedWithFirstCycle();
        schedule(id, pause());
        applyOn(id, NEXT);
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(queries.findDueForBilling(NEXT.plusYears(1), 10)).isEmpty();

        LocalDate resumed = LocalDate.of(2026, 5, 20);
        clock.moveTo(resumed);
        assertThat(changes.preview(id, resume(), self).preview().cycle().period().start()).isEqualTo(resumed);
        assertThat(resumeNow(id).status()).isEqualTo(ChangeStatus.APPLIED);

        Subscription subscription = queries.get(id);
        assertThat(subscription.status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscription.anchorDay()).isEqualTo(20);
        assertThat(subscription.nextServiceStart()).isEqualTo(resumed);
        assertThat(subscription.nextCycleNumber()).isEqualTo(2);
    }

    @Test
    @TlaInvariant("R01.R01_06_AppliedAsPreviewed")
    void R01_06_어제_확인한_재개는_오늘_적용되지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        schedule(id, pause());
        applyOn(id, NEXT);
        ConfirmedChange yesterday = confirmed(id, resume());
        clock.advance(Duration.ofDays(1));
        assertThatThrownBy(() -> changes.resume(id, yesterday, key(), self)).satisfies(is(ErrorCode.PREVIEW_STALE));
        assertThat(queries.get(id).status()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    @Test
    void UAT_02_기준일_변경은_다음_미확정_회차부터이고_확정한_회차는_그대로다() {
        SubscriptionId id = startedWithFirstCycle();
        String finalized = cycles();
        ScheduledChange withdrawn = schedule(id, anchor(15));
        assertThat(withdrawn.preview().cycle().period().start()).isEqualTo(NEXT);
        assertThat(withdrawn.preview().before().anchorDay()).isEqualTo(2);
        changes.withdraw(id, withdrawn.id(), "취소", key(), self);

        ScheduledChange applied = schedule(id, anchor(20));
        applyOn(id, NEXT);

        assertThat(find(withdrawn).status()).isEqualTo(ChangeStatus.WITHDRAWN);
        assertThat(find(applied).status()).isEqualTo(ChangeStatus.APPLIED);
        assertThat(queries.get(id).anchorDay()).isEqualTo(20);
        // 회차 번호와 시작일은 그대로라 같은 회차가 새로 생기지 않는다.
        assertThat(queries.get(id).nextCycleNumber()).isEqualTo(2);
        assertThat(queries.get(id).nextServiceStart()).isEqualTo(NEXT);
        assertThat(cycles()).isEqualTo(finalized);
    }

    @Test
    void 즉시_업그레이드는_오늘부터_새_조건이고_변경_전후를_돌려준다() {
        SubscriptionId id = startedWithFirstCycle();
        receivable(id, 10_000);
        LocalDate day = JOINED.plusDays(10);
        clock.moveTo(day);
        var preview = changes.preview(id, upgradeNow(premium), self);
        var result = new AtomicReference<AppliedUpgrade>();
        inOperation(OperationType.CHARGE_UPGRADE, self, context ->
                result.set(commands.applyUpgradeNow(context, id, premium, preview.digest(), null)));

        assertThat(result.get().previous().planVersionId()).isEqualTo(basic);
        assertThat(result.get().current().planVersionId()).isEqualTo(premium);
        assertThat(result.get().from()).isEqualTo(day);
        assertThat(queries.termOn(id, day).planVersionId()).isEqualTo(premium);
        assertThat(queries.termOn(id, day.minusDays(1)).planVersionId()).isEqualTo(basic);
        assertThat(changes.changesOf(id, self)).singleElement().satisfies(change -> {
            assertThat(change.id()).isEqualTo(result.get().changeId());
            assertThat(change.status()).isEqualTo(ChangeStatus.APPLIED);
        });
    }

    @Test
    void 즉시_업그레이드의_납부기한은_기한이_지나고_미수가_없을_때만_7일_뒤다() {
        SubscriptionId id = startedWithFirstCycle();
        UUID receivable = receivable(id, 10_000);
        LocalDate due = JOINED.plusDays(7);
        clock.moveTo(due);
        assertThat(upgradeDueDate(id)).isEqualTo(due);
        LocalDate late = due.plusDays(5);
        clock.moveTo(late);
        assertThat(upgradeDueDate(id)).isEqualTo(due);
        pay(receivable);
        assertThat(upgradeDueDate(id)).isEqualTo(late.plusDays(7));
    }

    @Test
    @TlaInvariant("R01.R01_06_AppliedAsPreviewed")
    void R01_06_확인한_뒤_수납으로_납부기한이_달라졌으면_업그레이드하지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        UUID receivable = receivable(id, 10_000);
        clock.moveTo(JOINED.plusDays(12));
        String digest = changes.preview(id, upgradeNow(premium), self).digest();
        pay(receivable);
        assertThatThrownBy(() -> inOperation(OperationType.CHARGE_UPGRADE, self,
                context -> commands.applyUpgradeNow(context, id, premium, digest, null))).satisfies(is(ErrorCode.PREVIEW_STALE));
        assertThat(count("subscription_terms", "subscription_id = ?", id.value())).isEqualTo(1);
    }

    @Test
    void 운영자가_요금제를_바꾸려면_증빙이_있어야_하고_고객은_운영자의_예약을_취소할_수_없다() {
        SubscriptionId id = startedWithFirstCycle();
        String digest = changes.preview(id, plan(premium), OPERATOR).digest();
        assertThatThrownBy(() -> changes.schedule(id, new ConfirmedChange(plan(premium), digest, "인상", null), key(), OPERATOR))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        ScheduledChange change = changes.schedule(id, new ConfirmedChange(plan(premium), digest, "인상", "notice-1"), key(), OPERATOR);
        assertThat(change.consentRef()).isEqualTo("notice-1");
        assertThatThrownBy(() -> changes.withdraw(id, change.id(), "싫음", key(), self)).satisfies(is(ErrorCode.FORBIDDEN));
        var support = new Actor("park", Set.of(Role.SUPPORT_READONLY), null);
        assertThatThrownBy(() -> changes.withdraw(id, change.id(), "취소", key(), support)).satisfies(is(ErrorCode.FORBIDDEN));
    }

    @Test
    void R01_08_적용된_변경마다_전후_조건과_적용일과_처리일과_처리자와_사유가_남는다() {
        SubscriptionId id = startedWithFirstCycle();
        schedule(id, plan(cheap));
        schedule(id, anchor(15));
        applyOn(id, NEXT);
        finalizeCycle(id, NEXT.plusMonths(1));
        schedule(id, pause());
        applyOn(id, NEXT.plusMonths(1));
        clock.advance(Duration.ofDays(3));
        resumeNow(id);
        service.suspend(id, "이용 제한", key(), OPERATOR);
        clock.advance(Duration.ofDays(1));
        service.restore(id, "해제", key(), OPERATOR);
        schedule(id, cancel());
        finalizeCycle(id, queries.get(id).nextServiceStart().plusMonths(1));
        applyOn(id, queries.get(id).nextServiceStart());

        String changed = "entity_type = 'Subscription' AND action <> 'SUBSCRIPTION_STARTED'";
        assertThat(jdbc.sql("SELECT action FROM audit_logs WHERE " + changed + " ORDER BY recorded_at").query(String.class).list())
                .containsExactly("PLAN_CHANGED", "ANCHOR_DAY_CHANGED", "SUBSCRIPTION_PAUSED", "SUBSCRIPTION_RESUMED",
                        "SUBSCRIPTION_SUSPENDED", "SUBSCRIPTION_RESTORED", "SUBSCRIPTION_CANCELLED");
        assertThat(count("audit_logs", changed + """
                 AND before_value IS NOT NULL AND after_value IS NOT NULL AND before_value <> after_value
                 AND effective_date IS NOT NULL AND recorded_at IS NOT NULL AND actor_id <> '' AND reason <> ''"""))
                .isEqualTo(7);
        assertThat(jdbc.sql("""
                SELECT (before_value #>> '{subscription,anchorDay}') || '>' || (after_value #>> '{subscription,anchorDay}')
                       || ' ' || effective_date || ' ' || reason
                FROM audit_logs WHERE action = 'ANCHOR_DAY_CHANGED'""").query(String.class).single())
                .isEqualTo("2>15 2026-04-02 고객 요청");
    }

    private ScheduledChange reconfirm(SubscriptionId id, ScheduledChange held, String digest, String consentRef, Actor actor) {
        return changes.reconfirm(id, held.id(), digest, "다시 확인", consentRef, key(), actor);
    }

    private LocalDate upgradeDueDate(SubscriptionId id) {
        ChangeRequest request = upgradeNow(premium);
        return changes.preview(id, request, self).preview().dueDate();
    }

    private UUID receivable(SubscriptionId id, long amount) {
        UUID cycle = jdbc.sql("SELECT id FROM billing_cycles WHERE subscription_id = ?").param(id.value()).query(UUID.class).single();
        return data.receivable(new CycleId(cycle), Money.won(amount)).value();
    }

    private void pay(UUID receivable) {
        jdbc.sql("UPDATE receivables SET allocated = principal, balance = 0 WHERE id = ?").param(receivable).update();
    }

    private String cycles() {
        return jdbc.sql("SELECT string_agg(c::text, ';' ORDER BY cycle_number) FROM billing_cycles c").query(String.class).single();
    }
}
