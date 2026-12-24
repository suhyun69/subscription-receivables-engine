package com.example.subscription.collections.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger.Recorded;
import com.example.subscription.collections.application.port.ReceiptLedger.Return;
import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

@IntegrationTest
class ReceiptLedgerTest extends LedgerFixture {

    @Autowired
    MutableClock clock;

    // ---- R05-01, R05-02 수납 등록

    @Test
    @TlaInvariant("R05.R05_01_ReceiptHasEvidence")
    void R05_01_확인된_거래라는_근거가_없으면_수납을_저장하지_않는다() {
        var transfer = NewReceipt.Method.BANK_TRANSFER;
        var amount = Money.won(3);
        for (NewReceipt noEvidence : List.of(
                new NewReceipt(customer, transfer, "bank", "account", "txn", null, " ", RECEIVED_AT, amount),
                new NewReceipt(customer, transfer, "bank", "account", null, null, "proof", RECEIVED_AT, amount),
                new NewReceipt(customer, transfer, "", "account", "txn", null, "proof", RECEIVED_AT, amount),
                new NewReceipt(customer, transfer, "bank", null, "txn", null, "proof", RECEIVED_AT, amount),
                new NewReceipt(customer, transfer, "bank", "account", "txn", null, "proof", null, amount),
                new NewReceipt(customer, null, "bank", "account", "txn", null, "proof", RECEIVED_AT, amount))) {
            assertThatThrownBy(() -> record(customer, noEvidence)).satisfies(is(ErrorCode.INVALID_REQUEST));
        }
        assertThat(count("receipts")).isZero();
        assertThat(count("financial_operations")).isZero();
    }

    @Test
    @TlaInvariant("R05.R05_01_ReceiptHasEvidence")
    void R05_01_같은_외부_거래를_다시_받으면_수납은_하나로_남는다() {
        Recorded first = record(customer, deposit(customer, "txn", 3_000));
        assertThat(first.created()).isTrue();
        assertThat(record(customer, deposit(customer, "txn", 3_000))).isEqualTo(new Recorded(first.id(), false));

        assertThatThrownBy(() -> record(customer, deposit(customer, "txn", 2_999))).satisfies(is(ErrorCode.INVALID_STATE));
        var other = CustomerId.newId();
        assertThatThrownBy(() -> record(other, deposit(other, "txn", 3_000))).satisfies(is(ErrorCode.INVALID_STATE));

        assertThat(count("receipts")).isEqualTo(1);
        assertThat(count("receipt_movements")).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertConsistent(first.id());
    }

    @Test
    void 입금자를_정한_뒤에_은행이_같은_입금을_다시_알려도_그대로다() {
        ReceiptId id = record(null, deposit(null, "txn", 3_000)).id();
        // 고객은 identify로만 정한다. 등록이 성공한 것처럼 보이면 고객이 정해졌다고 오해한다.
        assertThatThrownBy(() -> record(customer, deposit(customer, "txn", 3_000))).satisfies(is(ErrorCode.INVALID_STATE));
        run(customer, context -> ledger.identify(context, id, customer));

        assertThat(record(null, deposit(null, "txn", 3_000))).isEqualTo(new Recorded(id, false));
        assertThat(receipts.get(id).customerId()).isEqualTo(customer);
    }

    @Test
    void R05_02_입금일과_거래_식별_정보와_금액과_수단을_남기고_모르는_입금자는_비워_둔다() {
        ReceiptId id = record(null, new NewReceipt(null, NewReceipt.Method.OTHER, "bank", "account-1", "txn", null, "proof-1",
                RECEIVED_AT, Money.won(3_000))).id();

        Receipt receipt = receipts.get(id);
        assertThat(receipt).isEqualTo(new Receipt(id, null, NewReceipt.Method.OTHER, "bank", "account-1", "txn", null,
                RECEIVED_AT, Money.won(3_000), Money.ZERO, Money.ZERO, Money.ZERO));
        assertThat(receipts.findByTransaction("bank", "account-1", "txn")).contains(receipt);
        assertThat(receipts.findByTransaction("bank", "account-2", "txn")).isEmpty();
        assertThatThrownBy(() -> receipts.get(ReceiptId.newId())).satisfies(is(ErrorCode.NOT_FOUND));
    }

    // ---- R05-06 고객 확인

    @Test
    @TlaInvariant("R05.R05_06_CustomerKnown")
    void R05_06_고객을_모르는_수납은_금액이_채권과_같아도_충당하지_않고_확인한_뒤에_충당한다() {
        ReceivableId receivable = data.receivable(customer, Money.won(2_000));
        ReceiptId id = received(null, 2_000);

        assertThatThrownBy(() -> allocate(id, receivable, 2_000)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> run(customer, context -> ledger.reserveRefund(context, id, RefundId.newId(), Money.won(1))))
                .satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(receipts.get(id).unallocated()).isEqualTo(Money.won(2_000));
        assertThat(count("allocations")).isZero();

        run(customer, context -> ledger.identify(context, id, customer));
        allocate(id, receivable, 2_000);
        assertThat(receipts.get(id).unallocated()).isEqualTo(Money.ZERO);
        assertConsistent(id);
    }

    @Test
    @TlaInvariant("R05.R05_06_CustomerKnown")
    void R05_06_고객은_한_번만_정하고_다른_고객의_채권에는_충당하지_않는다() {
        ReceiptId id = received(null, 2_000);
        run(customer, context -> ledger.identify(context, id, customer));
        var other = CustomerId.newId();
        assertThatThrownBy(() -> run(other, context -> ledger.identify(context, id, other))).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(receipts.findByCustomer(customer)).extracting(Receipt::id).containsExactly(id);
        assertThat(receipts.findByCustomer(other)).isEmpty();

        ReceivableId others = data.receivable(other, Money.won(2_000));
        assertThatThrownBy(() -> allocate(id, others, 1_000)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> run(other, context -> ledger.allocate(context, id, others, Money.won(1_000), "사유")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("allocations")).isZero();
        assertConsistent(id);
    }

    // ---- R05-05 한도

    @Test
    @TlaInvariant("R05.R05_05_WithinReceipt")
    void R05_05_여러_채권에_나눠_충당해도_합이_받은_금액을_넘지_않는다() {
        ReceiptId id = received(customer, 3_000);
        allocate(id, data.receivable(customer, Money.won(2_000)), 2_000);
        ReceivableId second = data.receivable(customer, Money.won(2_000));

        assertThatThrownBy(() -> allocate(id, second, 1_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        allocate(id, second, 1_000);
        assertThatThrownBy(() -> allocate(id, second, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));

        assertThat(receipts.get(id).allocated()).isEqualTo(Money.won(3_000));
        assertConsistent(id);
    }

    @Test
    @TlaInvariant("R05.R05_05_WithinReceipt")
    void R05_05_한_거래에서_여러_번_충당해도_앞의_충당을_뺀_금액까지만_쓴다() {
        ReceiptId id = received(customer, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(9_000));
        assertThatThrownBy(() -> run(customer, context -> {
            ledger.allocate(context, id, receivable, Money.won(2_000), "사유");
            ledger.allocate(context, id, receivable, Money.won(2_000), "사유");
        })).satisfies(is(ErrorCode.BALANCE_CHANGED));
        // 뒤의 충당이 거부되면 앞의 것도 남지 않는다.
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(3_000));
        assertThat(count("allocations")).isZero();
        assertConsistent(id);
    }

    @Test
    void 금액이_0_이하이거나_사유가_없으면_충당도_취소도_하지_않는다() {
        ReceiptId id = received(customer, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(2_000));
        AllocationId allocation = allocate(id, receivable, 1_000);
        for (long amount : new long[] {0, -1}) {
            assertThatThrownBy(() -> allocate(id, receivable, amount)).satisfies(is(ErrorCode.INVALID_REQUEST));
            assertThatThrownBy(() -> reverse(allocation, amount)).satisfies(is(ErrorCode.INVALID_REQUEST));
        }
        assertThatThrownBy(() -> run(customer, context -> ledger.allocate(context, id, receivable, Money.won(1), " ")))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> run(customer, context -> ledger.reverseAllocation(context, allocation, Money.won(1), null)))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(count("allocations")).isEqualTo(1);
    }

    // ---- R05-07 충당 취소

    @Test
    @TlaInvariant({"R05.R05_07_CancelWithinOriginal", "R05.R05_07_RowsKept"})
    void R05_07_나눠_취소해도_누계가_원래_충당액을_넘지_않고_원래_기록이_남는다() {
        ReceiptId id = received(customer, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(2_000));
        AllocationId original = allocate(id, receivable, 2_000);

        AllocationId first = reverse(original, 1_500);
        // 이미 취소한 금액을 빼지 않으면 통과하는 금액이다.
        assertThatThrownBy(() -> reverse(original, 1_500)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThat(receipts.allocation(original).effective()).isEqualTo(Money.won(500));
        AllocationId second = reverse(original, 500);
        assertThatThrownBy(() -> reverse(original, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> reverse(first, 1)).satisfies(is(ErrorCode.INVALID_REQUEST));

        List<Allocation> rows = receipts.allocationsOf(id);
        assertThat(rows).extracting(Allocation::id).containsExactly(original, first, second);
        assertThat(rows).extracting(row -> row.amount().amount()).containsExactly(2_000L, -1_500L, -500L);
        assertThat(rows).extracting(Allocation::reverses).containsExactly(null, original, original);
        assertThat(rows).allSatisfy(row -> assertThat(row.effective()).isEqualTo(Money.ZERO));
        assertThat(rows).extracting(Allocation::reason).containsExactly("입금 대조", "잘못 충당", "잘못 충당");
        assertThat(rows).extracting(Allocation::actorId).containsOnly("kim");
        assertThat(receipts.effectiveAllocationsOf(receivable)).isEmpty();

        // 푼 돈은 다시 충당할 수 있다.
        allocate(id, receivable, 2_000);
        assertConsistent(id);
    }

    @Test
    void 채권에_남은_충당은_최근_것부터_돌려준다() {
        ReceivableId receivable = data.receivable(customer, Money.won(9_000));
        var ids = new ArrayList<AllocationId>();
        for (int i = 0; i < 3; i++) {
            ids.add(allocate(received(customer, 3_000), receivable, 1_000));
            clock.advance(Duration.ofSeconds(1));
        }
        reverse(ids.get(1), 1_000);
        reverse(ids.get(0), 400);
        List<Allocation> effective = receipts.effectiveAllocationsOf(receivable);
        assertThat(effective).extracting(Allocation::id).containsExactly(ids.get(2), ids.get(0));
        assertThat(effective).extracting(Allocation::effective).containsExactly(Money.won(1_000), Money.won(600));
    }

    /** 한 거래의 충당은 저장 시각이 같다. 번호는 무작위라 여러 번 해도 순서가 맞아야 한다. */
    @Test
    void 한_거래에서_여러_수납을_충당해도_나중에_기록한_것부터_돌려준다() {
        ReceivableId receivable = data.receivable(customer, Money.won(9_000));
        var sources = List.of(received(customer, 1_000), received(customer, 1_000), received(customer, 1_000),
                received(customer, 1_000), received(customer, 1_000), received(customer, 1_000));
        var recorded = new ArrayList<AllocationId>();
        run(customer, context -> sources.forEach(source ->
                recorded.add(ledger.allocate(context, source, receivable, Money.won(1_000), "입금 대조"))));
        assertThat(receipts.effectiveAllocationsOf(receivable)).extracting(Allocation::id)
                .containsExactlyElementsOf(recorded.reversed());
    }

    /** 수납 셋과 채권 셋에서 충당, 취소, 환불 묶기와 풀기, 반환을 무작위로 되풀이한다. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4})
    @TlaInvariant({"R05.R05_05_WithinReceipt", "R05.R05_07_CancelWithinOriginal", "R05.R05_07_RowsKept"})
    void R05_05_R05_07_무작위로_반복해도_한도를_지키고_기록의_합이_저장된_금액과_같다(long seed) {
        var random = new Random(seed);
        List<ReceiptId> ids = List.of(received(customer, 3_000), received(customer, 2_000), received(customer, 1));
        List<ReceivableId> targets = List.of(data.receivable(customer, Money.won(5_000)), data.receivable(customer, Money.won(5_000)));
        var allocations = new ArrayList<AllocationId>();
        int done = 0;
        int refused = 0;

        for (int step = 0; step < 120; step++) {
            ReceiptId id = ids.get(random.nextInt(ids.size()));
            List<List<Row>> rowsBefore = rows(ids);
            Receipt before = receipts.get(id);
            long amount = 1 + random.nextInt(1_500);
            int choice = random.nextInt(10);
            boolean expected;
            Runnable action;
            if (choice < 5) {
                expected = amount <= before.available().amount();
                action = () -> allocations.add(allocate(id, targets.get(random.nextInt(targets.size())), amount));
            } else if (choice < 9 && !allocations.isEmpty()) {
                AllocationId target = allocations.get(random.nextInt(allocations.size()));
                expected = amount <= receipts.allocation(target).effective().amount();
                action = () -> reverse(target, amount);
            } else {
                RefundId refund = refund(id, amount);
                expected = amount <= before.available().amount();
                boolean confirm = random.nextInt(4) == 0;
                action = () -> {
                    run(customer, context -> ledger.reserveRefund(context, id, refund, Money.won(amount)));
                    assertConsistent(id);
                    run(customer, context -> {
                        if (confirm) {
                            ledger.confirmReturn(context, id, returned(ReturnKind.REFUND, amount, refund.toString(), refund));
                        } else {
                            ledger.releaseRefund(context, id, refund, Money.won(amount));
                        }
                    });
                };
            }
            if (expected) {
                action.run();
                done++;
            } else {
                assertThatThrownBy(action::run).satisfies(is(ErrorCode.BALANCE_CHANGED));
                refused++;
            }
            ids.forEach(this::assertConsistent);
            for (AllocationId allocation : allocations) {
                assertThat(receipts.allocation(allocation).effective().negative()).isFalse();
            }
            // 앞서 저장한 줄은 지워지거나 바뀌지 않는다.
            List<List<Row>> rowsAfter = rows(ids);
            for (int i = 0; i < ids.size(); i++) {
                assertThat(rowsAfter.get(i).subList(0, rowsBefore.get(i).size())).isEqualTo(rowsBefore.get(i));
            }
        }
        assertThat(done).isGreaterThan(20);
        assertThat(refused).isGreaterThan(20);
    }

    /** 저장한 뒤 바뀌면 안 되는 값. */
    private record Row(AllocationId id, ReceivableId receivable, Money amount, AllocationId reverses, String reason) {
    }

    private List<List<Row>> rows(List<ReceiptId> ids) {
        return ids.stream().map(id -> receipts.allocationsOf(id).stream()
                .map(row -> new Row(row.id(), row.receivableId(), row.amount(), row.reverses(), row.reason())).toList()).toList();
    }

    // ---- 환불 예약과 확인된 반환

    @Test
    void 결과를_기다리는_환불_금액은_미충당에_남지만_충당과_다른_환불에_쓰지_못한다() {
        ReceiptId id = received(customer, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(5_000));
        RefundId refund = refund(id, 2_000);
        run(customer, context -> ledger.reserveRefund(context, id, refund, Money.won(2_000)));

        assertThat(receipts.get(id).unallocated()).isEqualTo(Money.won(3_000));
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(1_000));
        assertThatThrownBy(() -> allocate(id, receivable, 1_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        RefundId another = refund(id, 1_001);
        assertThatThrownBy(() -> run(customer, context -> ledger.reserveRefund(context, id, another, Money.won(1_001))))
                .satisfies(is(ErrorCode.BALANCE_CHANGED));
        // 같은 환불로 두 번 묶지 않고, 묶지 않은 환불로 남의 금액을 풀지 않는다.
        assertThatThrownBy(() -> run(customer, context -> ledger.reserveRefund(context, id, refund, Money.won(1))))
                .satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> run(customer, context -> ledger.releaseRefund(context, id, another, Money.won(1))))
                .satisfies(is(ErrorCode.INVALID_STATE));

        run(customer, context -> ledger.releaseRefund(context, id, refund, Money.won(2_000)));
        assertThatThrownBy(() -> run(customer, context -> ledger.releaseRefund(context, id, refund, Money.won(1))))
                .satisfies(is(ErrorCode.INVALID_STATE));
        allocate(id, receivable, 3_000);
        assertConsistent(id);
    }

    @Test
    void 확인된_환불은_묶어_둔_금액에서_한_번만_빠진다() {
        ReceiptId id = received(customer, 3_000);
        RefundId refund = refund(id, 2_000);
        var confirmed = returned(ReturnKind.REFUND, 2_000, "refund-txn", refund);
        assertThatThrownBy(() -> confirm(id, confirmed)).satisfies(is(ErrorCode.INVALID_STATE));
        run(customer, context -> ledger.reserveRefund(context, id, refund, Money.won(2_000)));

        assertThat(confirm(id, confirmed)).isTrue();
        assertThat(confirm(id, confirmed)).isFalse();

        Receipt receipt = receipts.get(id);
        assertThat(receipt.returned()).isEqualTo(Money.won(2_000));
        assertThat(receipt.reserved()).isEqualTo(Money.ZERO);
        assertThat(receipt.available()).isEqualTo(Money.won(1_000));
        assertThat(count("receipt_returns")).isEqualTo(1);
        assertThatThrownBy(() -> run(customer, context -> ledger.reserveRefund(context, id, refund, Money.won(1))))
                .satisfies(is(ErrorCode.INVALID_STATE));
        assertConsistent(id);
    }

    @Test
    void 강제로_반환된_금액은_충당을_먼저_풀어야_기록할_수_있다() {
        ReceiptId id = received(customer, 3_000);
        AllocationId allocation = allocate(id, data.receivable(customer, Money.won(3_000)), 3_000);
        var chargeback = returned(ReturnKind.CHARGEBACK, 3_000, "cb-1", null);
        assertThatThrownBy(() -> confirm(id, chargeback)).satisfies(is(ErrorCode.BALANCE_CHANGED));

        run(customer, context -> {
            ledger.reverseAllocation(context, allocation, Money.won(3_000), "차지백");
            assertThat(ledger.confirmReturn(context, id, chargeback)).isTrue();
        });
        assertThat(receipts.get(id).returned()).isEqualTo(Money.won(3_000));
        assertThat(receipts.get(id).unallocated()).isEqualTo(Money.ZERO);
        assertConsistent(id);
    }

    @Test
    void 같은_반환_거래에_금액이나_수납이_다르면_거부한다() {
        ReceiptId id = received(customer, 3_000);
        ReceiptId another = received(customer, 3_000);
        confirm(id, returned(ReturnKind.CANCELLATION, 1_000, "c-1", null));
        assertThatThrownBy(() -> confirm(id, returned(ReturnKind.CANCELLATION, 999, "c-1", null))).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> confirm(another, returned(ReturnKind.CANCELLATION, 1_000, "c-1", null)))
                .satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> confirm(id, returned(ReturnKind.REFUND, 1, "c-2", null))).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> confirm(id, returned(ReturnKind.CHARGEBACK, 1, " ", null))).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertConsistent(id);
        assertConsistent(another);
    }

    @Test
    void 입금자를_모르는_수납도_은행이_되돌려_가면_기록한다() {
        ReceiptId id = received(null, 3_000);
        run(null, context -> assertThat(ledger.confirmReturn(context, id, returned(ReturnKind.CANCELLATION, 3_000, "c-1", null))).isTrue());
        assertThat(receipts.get(id).available()).isEqualTo(Money.ZERO);
        assertConsistent(id);
    }

    @Test
    void 업무_결과마다_변경_이력과_외부로_보낼_이벤트가_남고_입금자_이름은_넣지_않는다() {
        ReceiptId id = received(null, 3_000);
        run(customer, context -> ledger.identify(context, id, customer));
        reverse(allocate(id, data.receivable(customer, Money.won(2_000)), 2_000), 2_000);
        confirm(id, returned(ReturnKind.CHARGEBACK, 1_000, "cb-1", null));

        assertThat(jdbc.sql("SELECT action FROM audit_logs").query(String.class).list()).containsExactlyInAnyOrder("RECEIPT_RECORDED",
                "RECEIPT_IDENTIFIED", "ALLOCATION_APPLIED", "ALLOCATION_REVERSED", "RECEIPT_RETURNED");
        assertThat(jdbc.sql("SELECT type FROM outbox_events").query(String.class).list())
                .containsExactlyInAnyOrder("RECEIPT_RECORDED", "ALLOCATION_APPLIED", "ALLOCATION_REVERSED", "RECEIPT_RETURNED");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM (SELECT payload::text AS t FROM outbox_events UNION ALL SELECT after_value::text FROM audit_logs
                                      UNION ALL SELECT before_value::text FROM audit_logs) x WHERE t LIKE '%입금자%'""")
                .query(Long.class).single()).isZero();
    }

    private boolean confirm(ReceiptId id, Return confirmed) {
        return run(customer, Boolean.class, context -> ledger.confirmReturn(context, id, confirmed));
    }
}
