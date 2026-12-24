package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CreditTest extends AdjustmentFixture {

    /** PRD R07의 검수 기준: 10,000원에서 3,000원을 차감하고 5,000원을 수납하면 2,000원이 남는다. */
    @Test
    @TlaInvariant("R02.R02_09_OnlyAdjustmentsChangeAmount")
    void R02_09_확정한_금액은_차감_문서와_거래로만_바뀌고_원본은_그대로다() {
        ReceivableId id = issued(10_000);
        Invoice original = documents(id).getFirst();

        Approval credited = done(credit(id, 3_000));
        paid(id, 5_000, 5_000);

        assertAmounts(id, 7_000, 5_000, 0);
        assertThat(receivables.get(id).balance()).isEqualTo(Money.won(2_000));
        assertThat(documents(id)).extracting(Invoice::kind, invoice -> invoice.amount().amount())
                .containsExactly(tuple(Invoice.Kind.ORIGINAL, 10_000L), tuple(Invoice.Kind.CREDIT_NOTE, -3_000L));
        assertThat(documents(id).getFirst()).isEqualTo(original);
        Invoice note = documents(id).getLast();
        assertThat(note.reason()).isEqualTo("장애 보상");
        assertThat(posted(credited, id)).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.CREDIT);
            assertThat(movement.invoiceId()).isEqualTo(note.id());
        });
        assertThat(events(credited)).containsExactlyInAnyOrder("INVOICE_ADJUSTED", "RECEIVABLE_ADJUSTED");
    }

    @Test
    @TlaInvariant("R02.R02_09_OnlyAdjustmentsChangeAmount")
    void R02_09_승인을_실행하기_전에는_금액이_바뀌지_않는다() {
        ReceivableId id = issued(10_000);
        approve(credit(id, 3_000));
        assertAmounts(id, 10_000, 0, 0);
        assertThat(documents(id)).hasSize(1);
    }

    /** UAT-11의 감액 부분. 명세의 creditisrefund는 풀린 돈을 돌려준 것으로 본다. */
    @Test
    @TlaInvariant("R07.R07_03_ReleasedMoneyStays")
    void R07_03_UAT_11_완납된_청구를_감액하면_풀린_돈이_미충당으로_남고_반환되지_않는다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 10_000, 10_000);

        Approval credited = done(credit(id, 3_000));

        assertAmounts(id, 7_000, 7_000, 0);
        assertThat(receivables.get(id).state()).isEqualTo(CollectionState.PAID);
        assertThat(unallocated(receipt)).isEqualTo(3_000);
        assertThat(receipts.get(receipt).returned()).isEqualTo(Money.ZERO);
        assertThat(receipts.get(receipt).reserved()).isEqualTo(Money.ZERO);
        assertThat(posted(credited, id)).extracting(Movement::kind).containsExactly(MovementKind.UNALLOCATE, MovementKind.CREDIT);
        // 거래 도중에만 잔액이 생겼으므로 완납이나 재개를 다시 알리지 않는다.
        assertThat(events(credited)).containsExactlyInAnyOrder("ALLOCATION_REVERSED", "INVOICE_ADJUSTED", "RECEIVABLE_ADJUSTED");
    }

    @Test
    @TlaInvariant("R07.R07_03_ReleasedMoneyStays")
    void R07_03_여러_수납이면_가장_최근_충당부터_푼다() {
        ReceivableId id = issued(10_000);
        ReceiptId first = paid(id, 5_000, 5_000);
        ReceiptId second = paid(id, 3_000, 3_000);
        ReceiptId third = paid(id, 2_000, 2_000);

        done(credit(id, 4_000));

        assertAmounts(id, 6_000, 6_000, 0);
        assertThat(unallocated(first)).isZero();
        assertThat(unallocated(second)).isEqualTo(2_000);
        assertThat(unallocated(third)).isEqualTo(2_000);
    }

    @Test
    @TlaInvariant({"R07.R07_03_ReleasedMoneyStays", "R07.R07_06_ReversalWithinOriginal", "R07.BalanceNotNegative"})
    void R07_03_R07_06_상각을_먼저_되돌리고_모자라는_만큼만_충당을_푼다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 6_000, 6_000);
        done(writeOff(id, 1_000));
        done(writeOff(id, 3_000));

        // 순확정액이 9,000원이 되면 상각만 1,000원 넘친다.
        Approval first = done(credit(id, 1_000));
        assertAmounts(id, 9_000, 6_000, 3_000);
        assertThat(posted(first, id)).extracting(Movement::kind)
                .containsExactly(MovementKind.REVERSE_WRITE_OFF, MovementKind.CREDIT);
        assertThat(unallocated(receipt)).isZero();

        // 남은 상각 3,000원을 모두 되돌리고 충당 2,000원을 푼다.
        Approval second = done(credit(id, 5_000));
        assertAmounts(id, 4_000, 4_000, 0);
        assertThat(posted(second, id)).extracting(Movement::kind).containsExactly(MovementKind.REVERSE_WRITE_OFF,
                MovementKind.REVERSE_WRITE_OFF, MovementKind.UNALLOCATE, MovementKind.CREDIT);
        assertThat(unallocated(receipt)).isEqualTo(2_000);
        var writeOffs = receivables.movements(id).stream().filter(m -> m.kind() == MovementKind.WRITE_OFF).toList();
        for (Movement writeOff : writeOffs) {
            assertThat(sum(receivables.movements(id).stream().filter(m -> writeOff.id().equals(m.reverses()))
                    .map(Movement::amount).toList())).isEqualTo(writeOff.amount().negate());
        }
    }

    @Test
    void 미수가_남아_있으면_충당을_풀지_않고_전액을_감액하면_조정으로_끝난다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 4_000, 4_000);
        done(credit(id, 6_000));
        assertAmounts(id, 4_000, 4_000, 0);
        assertThat(unallocated(receipt)).isZero();

        done(credit(id, 4_000));
        assertAmounts(id, 0, 0, 0);
        assertThat(receivables.get(id).state()).isEqualTo(CollectionState.CLOSED_ADJUSTED);
        assertThat(unallocated(receipt)).isEqualTo(4_000);
    }

    /** 명세의 staleapproval과 같은 순서: 승인한 뒤 수납이 충당된다. */
    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인한_뒤_금액이_바뀌면_실행되지_않는다() {
        ReceivableId id = issued(10_000);
        Approval approved = approve(credit(id, 3_000));
        ReceiptId receipt = paid(id, 10_000, 10_000);

        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);

        assertAmounts(id, 10_000, 10_000, 0);
        assertThat(unallocated(receipt)).isZero();
        assertThat(documents(id)).hasSize(1);
    }

    @Test
    void 같은_잔액을_보고_승인한_감액_둘은_하나만_실행된다() {
        ReceivableId id = issued(10_000);
        Approval first = approve(credit(id, 3_000));
        Approval second = approve(credit(id, 3_000));
        assertThat(execute(first.id())).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(execute(second.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 7_000, 0, 0);
    }

    @Test
    void 순확정액보다_많거나_0_이하면_요청할_수_없다() {
        ReceivableId id = issued(10_000);
        assertThatThrownBy(() -> credit(id, 10_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> credit(id, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> credit(id, -1)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }
}
