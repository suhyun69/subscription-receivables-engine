package com.example.subscription.finance.settlement;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(LedgerScenario.class)
class SettlementServiceTest extends SettlementFixture {

    @Autowired
    SubscriptionCommands subscriptionCommands;
    @Autowired
    SubscriptionQueries subscriptions;
    @Autowired
    DisputeService disputes;
    @Autowired
    MutableClock clock;

    // R03-05

    /** 응답, 웹훅, 조회로 같은 결제 성공이 거듭 온다(R03_bad_nodedupe). */
    @Test
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_같은_결제_결과가_거듭_와도_한_번만_수납하고_충당한다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId first = cardPaid("pg-1", 6_000, receivable);
        assertThat(cardPaid("pg-1", 6_000, receivable)).isEqualTo(first);
        assertThat(cardPaid("pg-1", 6_000, receivable)).isEqualTo(first);

        assertThat(balance(receivable)).isEqualTo(4_000);
        assertThat(receipts.allocationsOf(first)).hasSize(1);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(count("outbox_events WHERE type = 'RECEIPT_RECORDED'")).isEqualTo(1);
        assertConsistent();
    }

    /** 담당자가 충당을 취소한 뒤에 늦은 웹훅이 와도 취소한 충당이 되살아나지 않는다. */
    @Test
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_이미_반영한_거래가_다시_오면_남은_미충당이_있어도_충당하지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId id = cardPaid("pg-1", 10_000, receivable);
        reverse(receipts.allocationsOf(id).getFirst().id(), null);

        assertThat(cardPaid("pg-1", 10_000, receivable)).isEqualTo(id);
        assertThat(balance(receivable)).isEqualTo(10_000);
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(10_000));

        assertThat(deposit("txn", 3_000, receivable).created()).isTrue();
        assertThat(deposit("txn", 3_000, receivable).created()).isFalse();
        assertThat(balance(receivable)).isEqualTo(7_000);
        assertConsistent();
    }

    // R03-07

    /** 결제 결과를 기다리는 동안 입금되고, 결제도 뒤늦게 성공한다(R03_bad_rejectdeposit, R03_bad_dropexcess). */
    @Test
    @TlaInvariant("R03.R03_07_MoneyKept")
    void UAT_10_R03_07_자동결제와_계좌입금이_겹치면_한도까지만_충당하고_나머지를_미충당으로_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        unknownAttempt(receivable, 10_000);

        var deposited = deposit("txn", 7_000, receivable);
        assertThat(deposited.created()).isTrue();
        assertThat(balance(receivable)).isEqualTo(3_000);

        ReceiptId card = cardPaid("pg-1", 10_000, receivable);
        assertThat(receipts.get(card).allocated()).isEqualTo(Money.won(3_000));
        assertThat(receipts.get(card).unallocated()).isEqualTo(Money.won(7_000));
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.PAID);

        // 채권이 이미 끝났어도 받은 돈은 남는다.
        ReceiptId late = cardPaid("pg-2", 10_000, receivable);
        assertThat(receipts.get(late).unallocated()).isEqualTo(Money.won(10_000));
        assertThat(receipts.allocationsOf(late)).isEmpty();
        assertThat(deposit("txn-2", 500, receivable).state().available()).isEqualTo(Money.won(500));
        assertConsistent();
    }

    @Test
    void 상각된_채권의_결제가_늦게_성공하면_상각을_되돌리지_않고_미충당으로_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        scenario.writeOff(customer, receivable, 9_000);
        ReceiptId id = cardPaid("pg-1", 10_000, receivable);
        assertThat(receipts.get(id).unallocated()).isEqualTo(Money.won(9_000));
        assertThat(receivables.get(receivable).writtenOff()).isEqualTo(Money.won(9_000));
        assertConsistent();
    }

    // R05-03

    @Test
    @TlaInvariant("R05.R05_03_AllocationComplete")
    void R05_03_모든_수기_충당에_수납과_채권과_처리자와_사유가_남는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId id = data.receipt(customer, Money.won(3_000));
        Allocation saved = allocate(id, receivable, 2_000).allocations().getFirst();
        assertThat(saved.receiptId()).isEqualTo(id);
        assertThat(saved.receivableId()).isEqualTo(receivable);
        assertThat(saved.actorId()).isEqualTo("kim");
        assertThat(saved.reason()).isEqualTo("입금 대조");
        assertThat(jdbc.sql("SELECT actor_id || '/' || reason FROM audit_logs WHERE action = 'ALLOCATION_APPLIED'")
                .query(String.class).single()).isEqualTo("kim/입금 대조");
        Movement movement = receivables.movements(receivable).getLast();
        assertThat(movement.allocationId()).isEqualTo(saved.id());
        assertThat(movement.reason()).isEqualTo("입금 대조");
    }

    /** 사유 없는 충당(R05_bad_noreason)과, 확인되지 않은 수납이나 고객의 충당. */
    @Test
    @TlaInvariant("R05.R05_03_AllocationComplete")
    void R05_03_사유나_확인된_수납이나_그_고객의_채권이_없으면_충당하지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId id = data.receipt(customer, Money.won(3_000));
        List<SettlementService.Line> lines = List.of(line(receivable, 1_000));
        assertThatThrownBy(() -> settlement.allocate(id, lines, " ", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> settlement.allocate(ReceiptId.newId(), lines, "사유", key(), KIM)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> allocate(data.receipt(null, Money.won(3_000)), receivable, 1_000)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> allocate(id, ReceivableId.newId(), 1_000)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> allocate(id, receivable, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> settlement.allocate(id, List.of(), "사유", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> settlement.allocate(id, List.of(line(receivable, 1), line(receivable, 1)), "사유", key(), KIM))
                .satisfies(is(ErrorCode.INVALID_REQUEST));

        ReceivableId others = scenario.opened(CustomerId.newId(), 10_000);
        assertThatThrownBy(() -> allocate(id, others, 1_000)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> deposit("txn", 1_000, receivable, others)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> cardPaid("pg-1", 1_000, others)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(count("allocations")).isZero();
        assertThat(count("receipts WHERE external_txn_id IN ('txn', 'pg-1')")).isZero();
    }

    @Test
    void 바로_충당하는_입금에는_고객과_입금일과_대상과_사유가_있어야_하고_카드_결제는_받지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        var valid = bank(customer, "txn", 1_000);
        var noDate = new NewReceipt(customer, valid.method(), valid.source(), valid.sourceAccount(), "txn", null, "proof-1", null,
                valid.amount());
        for (NewReceipt receipt : List.of(bank(null, "txn", 1_000), money(customer, NewReceipt.Method.CARD, "txn", 1_000), noDate)) {
            assertThatThrownBy(() -> settlement.deposit(receipt, List.of(receivable), "사유", key(), KIM))
                    .satisfies(is(ErrorCode.INVALID_REQUEST));
        }
        assertThatThrownBy(() -> settlement.deposit(valid, List.of(), "사유", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> settlement.deposit(valid, List.of(receivable), null, key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(count("receipts")).isZero();
    }

    @Test
    void 수납_담당자만_충당하고_취소하고_이의_제기를_표시한다() {
        var others = new Actor("choi", Set.of(Role.FINANCE_OPERATOR, Role.APPROVER, Role.SUPPORT_READONLY), null);
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId id = data.receipt(customer, Money.won(3_000));
        AllocationId allocation = allocate(id, receivable, 1_000).allocations().getFirst().id();
        assertThatThrownBy(() -> settlement.allocate(id, List.of(line(receivable, 1)), "사유", key(), others))
                .satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> settlement.reverse(allocation, null, "사유", key(), others)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> settlement.deposit(bank(customer, "t", 1), List.of(receivable), "사유", key(), others))
                .satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> disputes.setDisputed(receivable, true, "사유", key(), others)).satisfies(is(ErrorCode.FORBIDDEN));
    }

    // R05-04

    @Test
    @TlaInvariant("R05.R05_04_AppliedIsSumOfReceipts")
    void UAT_09_R05_04_카드_6000원과_계좌_2000원을_충당하면_2000원이_남고_3000원을_더_받으면_1000원이_미충당이다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        cardPaid("pg-1", 6_000, receivable);
        deposit("txn-1", 2_000, receivable);
        assertThat(balance(receivable)).isEqualTo(2_000);
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.PARTIALLY_PAID);

        ReceiptId third = data.receipt(customer, Money.won(3_000));
        assertThat(allocate(third, receivable, 2_000).available()).isEqualTo(Money.won(1_000));
        assertThat(balance(receivable)).isZero();
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.PAID);
        assertThat(receipts.effectiveAllocationsOf(receivable)).extracting(allocation -> allocation.effective().amount())
                .containsExactly(2_000L, 2_000L, 6_000L);
        assertThat(count("outbox_events WHERE type = 'RECEIVABLE_SETTLED'")).isEqualTo(1);
        assertConsistent();
    }

    /** 두 원장 가운데 하나만 저장되는 일이 없다(R05_bad_splitsave). */
    @Test
    @TlaInvariant("R05.R05_04_AppliedIsSumOfReceipts")
    void R05_04_여러_채권_가운데_하나라도_한도를_넘으면_모두_저장하지_않는다() {
        ReceivableId a = scenario.opened(customer, 5_000);
        ReceivableId b = scenario.opened(customer, 2_000);
        ReceiptId id = data.receipt(customer, Money.won(10_000));
        // b에서 수납 쪽을 기록한 뒤 채권 쪽이 거부한다.
        assertThatThrownBy(() -> settlement.allocate(id, List.of(line(a, 5_000), line(b, 2_001)), "사유", key(), KIM))
                .satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThat(count("allocations")).isZero();
        assertThat(balance(a)).isEqualTo(5_000);
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(10_000));
        assertConsistent();
    }

    @Test
    void 한_수납을_여러_채권에_충당하면_적은_순서와_금액대로_한_거래에_남고_같은_요청은_한_번만_처리한다() {
        ReceivableId a = scenario.opened(customer, 5_000);
        ReceivableId b = scenario.opened(customer, 5_000);
        ReceiptId id = data.receipt(customer, Money.won(7_000));
        String key = key();
        var lines = List.of(line(b, 4_000), line(a, 1_000));
        var state = settlement.allocate(id, lines, "사유", key, KIM);
        assertThat(settlement.allocate(id, lines, "사유", key, KIM)).isEqualTo(state);
        assertThat(state.available()).isEqualTo(Money.won(2_000));
        assertThat(state.allocations()).extracting(Allocation::receivableId).containsExactly(b, a);
        assertThat(state.allocations()).extracting(allocation -> allocation.amount().amount()).containsExactly(4_000L, 1_000L);
        assertThat(count("financial_operations WHERE type = 'ALLOCATE' AND actor_id = 'kim'"
                + " AND id IN (SELECT operation_id FROM allocations)")).isEqualTo(1);
        assertConsistent();
    }

    @Test
    void 여러_채권을_정한_입금은_정한_순서대로_남은_잔액까지_충당한다() {
        ReceivableId a = scenario.opened(customer, 5_000);
        ReceivableId b = scenario.opened(customer, 5_000);
        ReceivableId c = scenario.opened(customer, 5_000);
        deposit("txn", 7_000, b, a, c);
        assertThat(List.of(balance(a), balance(b), balance(c))).containsExactly(3_000L, 0L, 5_000L);
        assertConsistent();
    }

    // R08-05

    @Test
    @TlaInvariant("R08.R08_05_NeverBelowZero")
    void R08_05_채권의_잔액이나_수납의_쓸_수_있는_금액을_넘는_충당은_거부한다() {
        ReceivableId small = scenario.opened(customer, 2_000);
        ReceivableId large = scenario.opened(customer, 9_000);
        ReceiptId id = data.receipt(customer, Money.won(3_000));
        assertThatThrownBy(() -> allocate(id, small, 2_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> allocate(id, large, 3_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        allocate(id, small, 2_000);
        assertThatThrownBy(() -> allocate(id, small, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThat(allocate(id, large, 1_000).available()).isEqualTo(Money.ZERO);
        assertThatThrownBy(() -> allocate(id, large, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertConsistent();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3})
    @TlaInvariant({"R03.R03_07_MoneyKept", "R05.R05_04_AppliedIsSumOfReceipts", "R08.R08_05_NeverBelowZero"})
    void R08_05_무작위로_수납하고_충당하고_취소해도_한도와_합이_맞는다(long seed) {
        var random = new Random(seed);
        List<ReceivableId> targets = List.of(scenario.opened(customer, 5_000), scenario.opened(customer, 8_000));
        for (int i = 0; i < 40; i++) {
            ReceivableId target = targets.get(random.nextInt(targets.size()));
            long amount = 1 + random.nextInt(4_000);
            var all = receipts.findByCustomer(customer);
            var allocations = targets.stream().flatMap(id -> receipts.effectiveAllocationsOf(id).stream()).toList();
            int action = random.nextInt(5);
            String transaction = "txn-" + random.nextInt(6);
            try {
                if (action == 0) {
                    // 같은 번호가 다른 금액으로 오면 거부된다.
                    deposit(transaction, amount, target);
                } else if (action == 1) {
                    cardPaid(transaction, 1_000L * (1 + transaction.charAt(4) - '0'), target);
                } else if (action == 2 && !all.isEmpty()) {
                    allocate(all.get(random.nextInt(all.size())).id(), target, amount);
                } else if (action > 2 && !allocations.isEmpty()) {
                    reverse(allocations.get(random.nextInt(allocations.size())).id(), action == 3 ? null : (Long) amount);
                }
            } catch (BusinessException e) {
                assertThat(e.code()).isIn(ErrorCode.BALANCE_CHANGED, ErrorCode.INVALID_STATE);
            }
            assertConsistent();
        }
    }

    // UAT-13

    @Test
    @TlaInvariant({"R05.R05_04_AppliedIsSumOfReceipts", "R05.R05_07_RowsKept"})
    void UAT_13_잘못_충당한_것을_취소하고_다시_충당하면_사유와_원래_기록이_남고_두_잔액이_맞는다() {
        ReceivableId wrong = scenario.opened(customer, 5_000);
        ReceivableId right = scenario.opened(customer, 5_000);
        ReceiptId id = data.receipt(customer, Money.won(5_000));
        Allocation original = allocate(id, wrong, 5_000).allocations().getFirst();

        reverse(original.id(), 1_000L);
        assertThat(balance(wrong)).isEqualTo(1_000);
        var state = reverse(original.id(), null);
        assertThat(balance(wrong)).isEqualTo(5_000);
        assertThat(state.available()).isEqualTo(Money.won(5_000));
        assertThatThrownBy(() -> reverse(original.id(), null)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> reverse(original.id(), 1L)).satisfies(is(ErrorCode.BALANCE_CHANGED));

        var rows = allocate(id, right, 5_000).allocations();
        assertThat(balance(right)).isZero();
        assertThat(rows).extracting(allocation -> allocation.amount().amount()).containsExactly(5_000L, -1_000L, -4_000L, 5_000L);
        assertThat(rows.getFirst()).usingRecursiveComparison().ignoringFields("effective").isEqualTo(original);
        assertThat(rows.subList(1, 3)).allSatisfy(row -> {
            assertThat(row.reverses()).isEqualTo(original.id());
            assertThat(row.reason()).isEqualTo("잘못 충당");
            assertThat(row.actorId()).isEqualTo("kim");
        });
        assertThatThrownBy(() -> reverse(rows.get(1).id(), null)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> settlement.reverse(rows.getLast().id(), null, "", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(receivables.movements(wrong)).extracting(Movement::kind).containsExactly(MovementKind.ORIGIN,
                MovementKind.ALLOCATE, MovementKind.UNALLOCATE, MovementKind.UNALLOCATE);
        assertThat(count("outbox_events WHERE type = 'RECEIVABLE_REOPENED'")).isEqualTo(1);
        assertConsistent();
    }

    // 충당의 귀속일(Q50, Q53)

    /** R08_bad_beforeorigin의 순서: 채권이 생기기 전에 들어온 돈을 그 채권에 충당한다. */
    @Test
    @TlaInvariant({"R08.R08_05_NoAllocationBeforeOrigin", "R08.R08_05_PastNeverBelowZero"})
    void R08_05_채권이_생기기_전에_들어온_입금을_충당해도_발생일_전의_잔액은_0원이다() {
        clock.moveTo(LocalDate.of(2026, 3, 5));
        ReceivableId receivable = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 7));
        // 입금일은 3월 2일이다. 담당자의 충당과 바로 충당하는 입금, 늦게 확인한 카드 결제가 모두 같다.
        ReceiptId manual = settlement.deposit(bank(customer, "txn-0", 1_000), List.of(scenario.opened(customer, 0)), "입금", key(), KIM)
                .state().receipt().id();
        allocate(manual, receivable, 1_000);
        deposit("txn-1", 2_000, receivable);
        cardPaid("pg-1", 3_000, receivable);

        assertThat(asOf(receivable, 4)).isZero();
        assertThat(asOf(receivable, 5)).isEqualTo(4_000);
        assertPastNeverBelowZero(receivable);
        assertSameAllocationDates();
        assertThat(jdbc.sql("SELECT DISTINCT posting_date::text FROM receipt_movements WHERE kind = 'RECEIVE'")
                .query(String.class).list()).containsExactly("2026-03-02");
    }

    /** R08_bad_originonly의 순서: 추가 청구보다 먼저 들어온 돈으로 추가 청구한 몫까지 충당한다. */
    @Test
    @TlaInvariant("R08.R08_05_PastNeverBelowZero")
    void R08_05_추가_청구_전에_들어온_입금을_충당해도_과거_어느_날의_잔액도_0보다_작아지지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 5_000);
        clock.moveTo(LocalDate.of(2026, 3, 6));
        scenario.principal(customer, receivable, MovementKind.ADD_CHARGE, 5_000, null);
        clock.moveTo(LocalDate.of(2026, 3, 8));
        // 발생일의 잔액으로 되는 만큼은 입금일에, 추가 청구가 있어야 되는 충당은 추가 청구일에 넣는다.
        deposit("txn-1", 3_000, receivable);
        deposit("txn-2", 3_000, receivable);
        assertThat(allocationDates()).containsExactly("2026-03-02", "2026-03-06");
        assertThat(List.of(asOf(receivable, 2), asOf(receivable, 5), asOf(receivable, 6))).containsExactly(2_000L, 2_000L, 4_000L);
        assertPastNeverBelowZero(receivable);
        assertSameAllocationDates();
    }

    /** 뒤에 감액돼 잔액이 줄었으면 그날만 볼 때는 되는 충당도 그 뒤의 어느 날에 0보다 작아질 수 있다. */
    @Test
    @TlaInvariant("R08.R08_05_PastNeverBelowZero")
    void R08_05_입금일의_잔액이_충분해도_그_뒤에_모자란_날이_있으면_그_다음에_귀속한다() {
        ReceivableId receivable = scenario.opened(customer, 5_000);
        clock.moveTo(LocalDate.of(2026, 3, 4));
        scenario.principal(customer, receivable, MovementKind.CREDIT, 4_000, null);
        clock.moveTo(LocalDate.of(2026, 3, 6));
        scenario.principal(customer, receivable, MovementKind.ADD_CHARGE, 3_000, null);
        clock.moveTo(LocalDate.of(2026, 3, 8));
        deposit("txn", 4_000, receivable);
        assertThat(allocationDates()).containsExactly("2026-03-06");
        assertPastNeverBelowZero(receivable);
    }

    /** R08_bad_postoriginal의 순서: 마감한 날에 충당을 넣는다. */
    @Test
    @TlaInvariant("R08.R08_04_ClosedPeriodFrozen")
    void R08_04_충당할_날이_마감됐으면_양쪽_원장_모두_다음_열린_날짜에_넣는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 4, 3));
        jdbc.sql("UPDATE posting_gate SET closed_through = '2026-03-31'").update();
        deposit("txn", 1_000, receivable);
        assertThat(allocationDates()).containsExactly("2026-04-01");
        assertThat(asOf(receivable, 31)).isEqualTo(10_000);
        assertSameAllocationDates();
    }

    /** R08_bad_cashignored의 순서: 충당을 풀어 다른 채권에 다시 충당한다. 푼 날 전에는 쓸 수 없던 돈이다. */
    @Test
    @TlaInvariant("R08.R08_05_PastUnallocatedNeverBelowZero")
    void R08_05_충당을_풀어_다른_채권에_충당하면_푼_날에_귀속해_과거의_미충당액이_0보다_작아지지_않는다() {
        ReceivableId wrong = scenario.opened(customer, 10_000);
        ReceivableId right = scenario.opened(customer, 10_000);
        ReceiptId receipt = deposit("txn", 10_000, wrong).state().receipt().id();
        clock.moveTo(LocalDate.of(2026, 3, 10));
        settlement.reverse(receipts.allocationsOf(receipt).getFirst().id(), null, "잘못 충당", key(), KIM);
        clock.moveTo(LocalDate.of(2026, 3, 12));
        allocate(receipt, right, 10_000);

        assertThat(allocationDates()).containsExactlyInAnyOrder("2026-03-02", "2026-03-10");
        assertThat(List.of(asOf(wrong, 9), asOf(right, 9), asOf(wrong, 10), asOf(right, 10)))
                .containsExactly(0L, 10_000L, 10_000L, 0L);
        assertPastUnallocatedNeverBelowZero(receipt);
        assertSameAllocationDates();
    }

    /** 처음부터 남아 있던 만큼은 다른 충당을 푼 것과 상관없이 입금일에 넣는다. */
    @Test
    void 처음부터_미충당이던_금액은_나중에_충당해도_입금일에_귀속한다() {
        ReceivableId first = scenario.opened(customer, 6_000);
        ReceivableId second = scenario.opened(customer, 10_000);
        ReceiptId receipt = deposit("txn", 10_000, first).state().receipt().id();
        clock.moveTo(LocalDate.of(2026, 3, 10));
        settlement.reverse(receipts.allocationsOf(receipt).getFirst().id(), null, "잘못 충당", key(), KIM);
        allocate(receipt, second, 4_000);
        allocate(receipt, second, 6_000);
        assertThat(jdbc.sql("SELECT amount || ' ' || posting_date FROM allocations WHERE receivable_id = ? ORDER BY amount")
                .param(second.value()).query(String.class).list()).containsExactly("4000 2026-03-02", "6000 2026-03-10");
        assertPastUnallocatedNeverBelowZero(receipt);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4})
    @TlaInvariant({"R08.R08_05_PastNeverBelowZero", "R08.R08_05_NoAllocationBeforeOrigin"})
    void R08_05_무작위로_청구하고_감액하고_충당해도_과거의_잔액이_0보다_작지_않다(long seed) {
        var random = new Random(seed);
        clock.moveTo(LocalDate.of(2026, 3, 4));
        ReceivableId receivable = scenario.opened(customer, 5_000);
        for (int day = 4; day <= 20; day++) {
            clock.moveTo(LocalDate.of(2026, 3, day));
            long amount = 1 + random.nextInt(3_000);
            try {
                switch (random.nextInt(4)) {
                    case 0 -> scenario.principal(customer, receivable, MovementKind.ADD_CHARGE, amount, null);
                    case 1 -> scenario.principal(customer, receivable, MovementKind.CREDIT, amount, null);
                    default -> deposit("txn-" + day, amount, receivable);
                }
            } catch (BusinessException e) {
                assertThat(e.code()).isEqualTo(ErrorCode.BALANCE_CHANGED);
            }
            assertPastNeverBelowZero(receivable);
        }
        assertSameAllocationDates();
        assertConsistent();
    }

    private long asOf(ReceivableId id, int dayOfMarch) {
        return receivables.balanceAsOf(id, LocalDate.of(2026, 3, dayOfMarch), clock.instant()).amount();
    }

    private void assertPastUnallocatedNeverBelowZero(ReceiptId id) {
        for (int day = 1; day <= 31; day++) {
            assertThat(jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM receipt_movements WHERE receipt_id = ? AND posting_date <= ?")
                    .params(id.value(), LocalDate.of(2026, 3, day)).query(Long.class).single()).as("3월 " + day + "일").isNotNegative();
        }
    }

    private void assertPastNeverBelowZero(ReceivableId id) {
        for (int day = 1; day <= 31; day++) {
            assertThat(asOf(id, day)).as("3월 " + day + "일").isNotNegative();
        }
    }

    private List<String> allocationDates() {
        return jdbc.sql("SELECT posting_date::text FROM receivable_movements WHERE kind = 'ALLOCATE' ORDER BY seq")
                .query(String.class).list();
    }

    /** 충당 한 건의 귀속일이 충당 기록, 수납 변동, 채권 변동에서 모두 같다. */
    private void assertSameAllocationDates() {
        assertThat(count("allocations")).isPositive();
        assertThat(count("""
                allocations a JOIN receipt_movements r ON r.allocation_id = a.id JOIN receivable_movements v ON v.allocation_id = a.id
                WHERE r.posting_date <> v.posting_date OR r.occurred_on <> v.occurred_on OR a.posting_date <> v.posting_date"""))
                .isZero();
    }

    // Q24, Q07

    @Test
    void 마감된_날의_입금은_다음_열린_날짜에_넣고_입금일을_남긴다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 4, 3));
        jdbc.sql("UPDATE posting_gate SET closed_through = '2026-03-31'").update();
        deposit("txn", 1_000, receivable);
        cardPaid("pg-1", 1_000, receivable);
        assertThat(receivables.movements(receivable).subList(1, 3)).allSatisfy(movement -> {
            assertThat(movement.occurredOn()).isEqualTo(LocalDate.of(2026, 3, 2));
            assertThat(movement.postingDate()).isEqualTo(LocalDate.of(2026, 4, 1));
        });
    }

    @Test
    void Q07_미수를_모두_내면_미납으로_정지된_구독이_풀린다() {
        ReceivableId first = scenario.opened(customer, 10_000);
        ReceivableId second = nextCycle(first, 2, 5_000);
        SubscriptionId subscription = receivables.get(first).subscriptionId();
        scenario.run(customer, null, context -> {
            subscriptionCommands.suspendForArrears(context, subscription);
            return null;
        });

        cardPaid("pg-1", 10_000, first);
        assertThat(subscriptions.get(subscription).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        deposit("txn", 4_999, second);
        assertThat(subscriptions.get(subscription).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        allocate(data.receipt(customer, Money.won(1)), second, 1);
        assertThat(subscriptions.get(subscription).status()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void Q07_운영자가_정지한_구독은_미수를_내도_풀리지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        SubscriptionId subscription = receivables.get(receivable).subscriptionId();
        jdbc.sql("UPDATE subscriptions SET status = 'SUSPENDED', suspended_for = 'OPERATOR'").update();
        deposit("txn", 10_000, receivable);
        assertThat(subscriptions.get(subscription).status()).isEqualTo(SubscriptionStatus.SUSPENDED);
    }

    // Q20

    @Test
    void 이의_제기를_표시하거나_풀면_처리자와_사유가_남고_금액은_그대로다() {
        ReceivableId id = scenario.opened(customer, 10_000);
        var before = receivables.get(id);
        assertThat(disputes.setDisputed(id, true, "이중 청구 주장", key(), KIM).disputed()).isTrue();
        assertThatThrownBy(() -> disputes.setDisputed(id, true, "또", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(receivables.get(id).observedState()).isEqualTo(before.observedState());
        disputes.setDisputed(id, false, "확인 완료", key(), KIM);
        assertThatThrownBy(() -> disputes.setDisputed(id, false, " ", key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));

        assertThat(receivables.get(id)).isEqualTo(before);
        assertThat(receivables.movements(id)).hasSize(1);
        assertThat(jdbc.sql("SELECT action || '/' || actor_id || '/' || reason FROM audit_logs WHERE action LIKE '%DISPUTE%' ORDER BY action")
                .query(String.class).list()).containsExactly("RECEIVABLE_DISPUTED/kim/이중 청구 주장",
                "RECEIVABLE_DISPUTE_RESOLVED/kim/확인 완료");
    }

    @Test
    void 이의_제기_중인_채권도_담당자가_정하면_충당한다() {
        ReceivableId id = scenario.opened(customer, 10_000);
        disputes.setDisputed(id, true, "이중 청구 주장", key(), KIM);
        deposit("txn", 4_000, id);
        assertThat(balance(id)).isEqualTo(6_000);
        assertThat(receivables.get(id).disputed()).isTrue();
    }

    /** 응답을 받지 못해 결과를 모르는 결제. */
    private void unknownAttempt(ReceivableId receivable, long amount) {
        UUID method = UUID.randomUUID();
        jdbc.sql("INSERT INTO payment_methods VALUES (?, ?, 'fake', 'token', '****', 'ACTIVE', now())")
                .params(method, customer.value()).update();
        jdbc.sql("""
                INSERT INTO collection_cases (receivable_id, customer_id, dunning_policy_id, initial_collection_date,
                                              attempts_sent, max_attempts, status, created_at)
                VALUES (?, ?, ?, '2026-03-02', 1, 4, 'VERIFYING', now())""")
                .params(receivable.value(), customer.value(), data.policy("DUNNING", "{}").value()).update();
        jdbc.sql("""
                INSERT INTO payment_attempts (id, receivable_id, customer_id, attempt_no, amount, provider, payment_method_id,
                                              provider_request_key, status, prepared_at, dispatched_at)
                VALUES (?, ?, ?, 1, ?, 'fake', ?, 'key-1', 'UNKNOWN', now(), now())""")
                .params(UUID.randomUUID(), receivable.value(), customer.value(), amount, method).update();
    }
}
