package com.example.subscription.finance.issuance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.Set;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeCharge;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeRequest;
import com.example.subscription.finance.issuance.RecordedSchedule.Call;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.subscription.application.ChangeType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 3월 12일에 올리면 3/12~4/2의 21일을 31일로 나눈다. 12,000원이면 8,129원 - 6,774원 = 1,355원이다. */
class ImmediateUpgradeTest extends IssuanceTestSupport {

    static final LocalDate DUE = JOINED.plusDays(7);
    static final LocalDate LATE = LocalDate.of(2026, 3, 12);

    @Autowired
    ImmediateUpgrade upgrades;

    @Test
    void UAT_04_모두_낸_뒤_기한이_지나_올리면_추가_금액의_기한은_7일_뒤이고_자동결제를_다시_예약한다() {
        SubscriptionId id = startedWithFirstCycle();
        pay(receivable(id, 1), 10_000);
        clock.moveTo(LATE);
        UpgradeCharge charge = upgrade(id, premium);

        assertThat(charge.amount()).isEqualTo(Money.won(1_355));
        assertThat(charge.dueDate()).isEqualTo(LATE.plusDays(7));
        Receivable receivable = receivable(id, 1);
        assertThat(receivable.balance()).isEqualTo(Money.won(1_355));
        assertThat(receivable.dueDate()).isEqualTo(LATE.plusDays(7));
        assertThat(receivable.overdueOn(LATE)).isFalse();
        assertThat(schedule.calls()).containsExactly(new Call("open", receivable.id(), JOINED),
                new Call("reopen", receivable.id(), LATE));

        // 산정 근거를 확인할 수 있고 원본은 그대로다.
        var documents = billing.invoicesOf(charge.cycleId());
        assertThat(documents).extracting(Invoice::kind).containsExactly(Invoice.Kind.ORIGINAL, Invoice.Kind.DEBIT_NOTE);
        assertThat(documents.getFirst().amount()).isEqualTo(Money.won(10_000));
        assertThat(documents.getLast().id()).isEqualTo(charge.invoiceId());
        assertThat(documents.getLast().dueDate()).isEqualTo(LATE.plusDays(7));
        assertThat(documents.getLast().lines()).extracting(line -> line.amount().amount() + " " + line.quantityDays() + "/" + line.denominatorDays())
                .containsExactly("-6774 21/31", "8129 21/31");
        assertThat(receivables.movements(receivable.id())).last().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.ADD_CHARGE);
            assertThat(movement.invoiceId()).isEqualTo(charge.invoiceId());
        });
        assertThat(payload("RECEIVABLE_ADJUSTED")).containsEntry("amount", "1355").containsEntry("balance", "1355");
        assertThat(events("RECEIVABLE_REOPENED")).isEqualTo(1);
        assertThat(subscriptions.termOn(id, LATE).planVersionId()).isEqualTo(premium);
    }

    @Test
    void UAT_04_연체_중에_올려도_기한은_그대로라_연체가_풀리지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        clock.moveTo(LATE);
        assertThat(upgrade(id, premium).dueDate()).isEqualTo(DUE);
        Receivable receivable = receivable(id, 1);
        assertThat(receivable.balance()).isEqualTo(Money.won(11_355));
        assertThat(receivable.dueDate()).isEqualTo(DUE);
        assertThat(receivable.overdueOn(LATE)).isTrue();
    }

    @Test
    void 일부만_냈으면_기한이_그대로다() {
        SubscriptionId id = startedWithFirstCycle();
        pay(receivable(id, 1), 9_999);
        clock.moveTo(LATE);
        assertThat(upgrade(id, premium).dueDate()).isEqualTo(DUE);
        assertThat(receivable(id, 1).overdueOn(LATE)).isTrue();
    }

    @Test
    void 기한_당일까지는_모두_냈어도_회차의_기한을_따르고_다음_날부터_늦춘다() {
        SubscriptionId id = startedWithFirstCycle();
        pay(receivable(id, 1), 10_000);
        clock.moveTo(DUE);
        assertThat(upgrade(id, premium).dueDate()).isEqualTo(DUE);
        pay(receivable(id, 1), receivable(id, 1).balance().amount());
        clock.moveTo(DUE.plusDays(1));
        assertThat(upgrade(id, data.planVersion(Money.won(20_000))).dueDate()).isEqualTo(DUE.plusDays(8));
    }

    /** 잘못된 설계 doublecount: 차액을 다음 회차에도 넣는다. */
    @Test
    @TlaInvariant({"R02.R02_05_ChangeRecordedOnce", "R02.R02_09_OnlyAdjustmentsChangeAmount"})
    void R02_05_즉시_올린_차액은_추가_청구로만_한_번_기록되고_다음_회차에_더해지지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        clock.moveTo(LATE);
        UpgradeCharge charge = upgrade(id, premium);
        issueOn(NEXT);

        assertThat(jdbc.sql("SELECT kind || ':' || amount || ':' || change_id || ':' || invoice_id FROM plan_change_settlements")
                .query(String.class).list())
                .containsExactly("ADD_CHARGE:1355:" + charge.changeId() + ":" + charge.invoiceId());
        assertThat(original(finalized(id).get(1)).amount()).isEqualTo(Money.won(12_000));
        assertThat(receivable(id, 1).principal()).isEqualTo(Money.won(11_355));
    }

    @Test
    @TlaInvariant("R02.R02_05_ChangeRecordedOnce")
    void R02_05_다음_회차부터_내린_금액은_다음_회차_반영으로만_기록된다() {
        SubscriptionId id = startedWithFirstCycle();
        reserve(id, ChangeType.PLAN, cheap, null);
        issueOn(NEXT);
        assertThat(jdbc.sql("SELECT kind || ':' || amount FROM plan_change_settlements").query(String.class).list())
                .containsExactly("NEXT_CYCLE:-4000");
        assertThat(billing.invoicesOf(finalized(id).getFirst().id())).hasSize(1);
        assertThat(original(finalized(id).get(1)).amount()).isEqualTo(Money.won(6_000));
    }

    @Test
    void 금액이_0원인_회차에_올리면_회수_일정이_없어도_추가_청구일에_자동결제를_예약한다() {
        SubscriptionId id = start(customer, data.policy("DISCOUNT", "{\"percent\": 0, \"fixedAmount\": {\"amount\": 10000}, \"cycles\": null}"));
        issuance.issueDue();
        clock.moveTo(LATE);
        UpgradeCharge first = upgrade(id, premium);
        // 할인을 뺀 2,000원의 21/31이다.
        assertThat(first.amount()).isEqualTo(Money.won(1_355));
        assertThat(first.dueDate()).isEqualTo(LATE.plusDays(7));
        assertThat(events("RECEIVABLE_REOPENED")).isZero();
        tick();
        upgrade(id, data.planVersion(Money.won(15_000)));
        assertThat(schedule.calls()).containsExactly(new Call("reopen", first.receivableId(), LATE),
                new Call("reopen", first.receivableId(), LATE));
    }

    @Test
    void 확인한_뒤_수납으로_기한이_달라지면_거부하고_아무것도_남기지_않는다() {
        SubscriptionId id = startedWithFirstCycle();
        clock.moveTo(LATE);
        String confirmed = digest(id, premium);
        pay(receivable(id, 1), 10_000);
        assertThatThrownBy(() -> upgrades.upgrade(id, new UpgradeRequest(premium, confirmed, null), "올리기", key(), self))
                .satisfies(is(ErrorCode.PREVIEW_STALE));
        assertThat(count("invoices", "true")).isEqualTo(1);
        assertThat(receivable(id, 1).dueDate()).isEqualTo(DUE);
        assertThat(subscriptions.termOn(id, LATE).planVersionId()).isEqualTo(basic);
    }

    @Test
    void 같은_요청을_다시_보내면_처음_결과를_돌려준다() {
        SubscriptionId id = startedWithFirstCycle();
        var request = new UpgradeRequest(premium, digest(id, premium), null);
        UpgradeCharge first = upgrades.upgrade(id, request, "올리기", "k1", self);
        assertThat(upgrades.upgrade(id, request, "올리기", "k1", self)).isEqualTo(first);
        assertThat(count("invoices", "kind = 'DEBIT_NOTE'")).isEqualTo(1);
    }

    @Test
    void 본인이나_구독_운영자만_올릴_수_있고_운영자는_증빙이_있어야_한다() {
        SubscriptionId id = startedWithFirstCycle();
        var request = new UpgradeRequest(premium, digest(id, premium), null);
        var stranger = new Actor("other", Set.of(Role.CUSTOMER), CustomerId.newId());
        var finance = new Actor("lee", Set.of(Role.FINANCE_OPERATOR), null);
        assertThatThrownBy(() -> upgrades.upgrade(id, request, "올리기", key(), stranger)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> upgrades.upgrade(id, request, "올리기", key(), finance)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> upgrades.upgrade(id, request, "올리기", key(), OPERATOR)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> upgrades.upgrade(id, request, null, key(), self)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(count("invoices", "kind = 'DEBIT_NOTE'")).isZero();

        upgrades.upgrade(id, new UpgradeRequest(premium, request.previewDigest(), "call-7"), "전화 요청", key(), OPERATOR);
        assertThat(count("invoices", "kind = 'DEBIT_NOTE'")).isEqualTo(1);
    }

    /** 미리보기에 보인 금액과 기한이 실제 추가 청구와 같은지 매번 확인한다(Q30, Q33). */
    private UpgradeCharge upgrade(SubscriptionId id, PlanVersionId plan) {
        var preview = previewUpgrade(id, plan);
        UpgradeCharge charge = upgrades.upgrade(id, new UpgradeRequest(plan, digest(id, plan), null), "올리기", key(), self);
        assertThat(charge.dueDate()).isEqualTo(preview.dueDate());
        assertThat(charge.amount()).isEqualTo(preview.amount());
        assertThat(billing.invoice(charge.invoiceId()).lines()).isEqualTo(preview.lines());
        tick();
        return charge;
    }
}
