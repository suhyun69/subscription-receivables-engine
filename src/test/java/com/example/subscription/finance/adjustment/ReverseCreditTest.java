package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;

/** 잘못한 감액의 정정(Q41). */
@IntegrationTest
class ReverseCreditTest extends AdjustmentFixture {

    @Test
    @TlaInvariant({"R07.R07_06_ReversalWithinOriginal", "R07.R07_01_InvoiceUnchanged", "R02.R02_09_OnlyAdjustmentsChangeAmount"})
    void R07_06_정정이_원래_감액을_가리키고_원본과_감액_문서는_그대로다() {
        ReceivableId id = issued(10_000);
        MovementId credit = credited(id, 3_000);
        List<Invoice> before = documents(id);

        Approval reversed = done(reverseCredit(id, credit, 2_000));

        assertAmounts(id, 9_000, 0, 0);
        assertThat(documents(id)).startsWith(before.toArray(Invoice[]::new)).hasSize(3);
        Invoice note = documents(id).getLast();
        assertThat(note.kind()).isEqualTo(Invoice.Kind.DEBIT_NOTE);
        assertThat(note.amount()).isEqualTo(Money.won(2_000));
        assertThat(note.reason()).isEqualTo("감액 착오");
        assertThat(note.dueDate()).isEqualTo(DUE);
        assertThat(posted(reversed, id)).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.REVERSE_CREDIT);
            assertThat(movement.amount()).isEqualTo(Money.won(2_000));
            assertThat(movement.reverses()).isEqualTo(credit);
            assertThat(movement.invoiceId()).isEqualTo(note.id());
        });
        assertThat(events(reversed)).containsExactlyInAnyOrder("INVOICE_ADJUSTED", "RECEIVABLE_ADJUSTED");
        assertThat(adjusted(reversed)).isEqualTo("REVERSE_CREDIT:2000");
    }

    /** 명세의 overreversecredit: 이미 되돌린 금액을 빼지 않고 다시 되돌린다. */
    @Test
    @TlaInvariant("R07.R07_06_ReversalWithinOriginal")
    void R07_06_나눠_되돌려도_누계는_원래_감액을_넘을_수_없다() {
        ReceivableId id = issued(10_000);
        MovementId first = credited(id, 3_000);
        credited(id, 5_000);
        done(reverseCredit(id, first, 2_000));

        // 채권 전체에는 되돌릴 감액이 6,000원 남았지만 이 감액에서는 1,000원만 남았다.
        assertThatThrownBy(() -> reverseCredit(id, first, 1_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        done(reverseCredit(id, first, 1_000));
        assertThatThrownBy(() -> reverseCredit(id, first, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertAmounts(id, 5_000, 0, 0);
    }

    @Test
    @TlaInvariant({"R07.R07_06_ReversalWithinOriginal", "R07.R07_07_ApprovalUsedOnceAsIs"})
    void R07_06_같은_감액을_되돌리는_승인들을_동시에_실행해도_한도를_넘지_않는다() {
        ReceivableId id = issued(10_000);
        MovementId credit = credited(id, 3_000);
        List<Approval> approved = IntStream.range(0, 6).mapToObj(i -> approve(reverseCredit(id, credit, 2_000))).toList();

        List<ApprovalStatus> results = executeTogether(approved);

        assertThat(results).containsOnlyOnce(ApprovalStatus.EXECUTED);
        assertThat(results).filteredOn(ApprovalStatus.STALE::equals).hasSize(5);
        assertThat(reversedTotal(id, credit)).isEqualTo(Money.won(2_000));
        assertAmounts(id, 9_000, 0, 0);
    }

    /** 앞선 정정이 저장되기 전에 두 번째 연결이 시작하는 순서를 만든다. */
    @Test
    @TlaInvariant("R07.R07_06_ReversalWithinOriginal")
    void R07_06_앞선_정정이_끝나기_전에_온_정정은_기다렸다가_실행되지_않는다() throws Exception {
        ReceivableId id = issued(10_000);
        MovementId credit = credited(id, 3_000);
        Approval late = approve(reverseCredit(id, credit, 2_000));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var second = new CompletableFuture<ApprovalStatus>();
            run(Void.class, context -> {
                Invoice note = billing.addDebitNote(context, cycle(id), DUE,
                        List.of(new InvoiceLine(InvoiceLine.Type.ADJUSTMENT, Money.won(2_000), null, null, "감액 정정")), "먼저 온 정정");
                ledger.post(context, id, NewMovement.reverseCredit(Money.won(2_000), note.id(), credit));
                pool.execute(() -> {
                    try {
                        second.complete(execute(late.id()));
                    } catch (Throwable e) {
                        second.completeExceptionally(e);
                    }
                });
                awaitBlocked();
                return null;
            });
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ApprovalStatus.STALE);
        }
        assertThat(reversedTotal(id, credit)).isEqualTo(Money.won(2_000));
        assertAmounts(id, 9_000, 0, 0);
    }

    /** 다른 감액이 대신 늘어 채권의 금액이 승인할 때와 같아져도, 이 감액에서 남은 금액이 다르면 실행하지 않는다. */
    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_채권의_금액이_같아도_되돌릴_감액이_이미_줄었으면_다시_승인받는다() {
        ReceivableId id = issued(10_000);
        MovementId credit = credited(id, 3_000);
        Approval approved = approve(reverseCredit(id, credit, 3_000));
        done(reverseCredit(id, credit, 1_000));
        credited(id, 1_000);
        assertAmounts(id, 7_000, 0, 0);

        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 7_000, 0, 0);
    }

    /** 명세의 도달 확인 NeverCreditTakenBack과 같은 상황: 감액으로 충당이 풀린 뒤 감액을 되돌려 미수가 다시 생긴다. */
    @Test
    @TlaInvariant("R07.R07_03_ReleasedMoneyStays")
    void R07_03_정정해도_감액_때_풀린_충당은_되살아나지_않고_미수가_생긴다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 10_000, 10_000);
        MovementId credit = credited(id, 3_000);

        Approval reversed = done(reverseCredit(id, credit, 3_000));

        assertAmounts(id, 10_000, 7_000, 0);
        assertThat(unallocated(receipt)).isEqualTo(3_000);
        assertThat(posted(reversed, id)).extracting(Movement::kind).containsExactly(MovementKind.REVERSE_CREDIT);
        assertThat(events(reversed)).contains("RECEIVABLE_REOPENED");
    }

    @Test
    void 정정해도_감액_때_되돌린_상각은_되살아나지_않는다() {
        ReceivableId id = issued(10_000);
        done(writeOff(id, 10_000));
        MovementId credit = credited(id, 4_000);
        assertAmounts(id, 6_000, 0, 6_000);
        done(reverseCredit(id, credit, 4_000));
        assertAmounts(id, 10_000, 0, 6_000);
    }

    /** 취소는 그때까지의 감액까지 합쳐 끝낸다(Q22). 되돌리면 취소한 청구의 금액이 대체 청구에 더해진다. */
    @Test
    void 취소한_청구의_감액은_되돌릴_수_없고_재발행한_뒤의_감액은_되돌릴_수_있다() {
        ReceivableId id = issued(10_000);
        MovementId old = credited(id, 3_000);
        InvoiceId original = effective(id);
        done(voidInvoice(original));
        assertThatThrownBy(() -> reverseCredit(id, old, 1)).satisfies(is(ErrorCode.INVALID_STATE));

        done(reissue(original, 9_000));
        assertThatThrownBy(() -> reverseCredit(id, old, 1)).satisfies(is(ErrorCode.INVALID_STATE));
        MovementId recent = credited(id, 2_000);
        done(reverseCredit(id, recent, 2_000));
        assertAmounts(id, 9_000, 0, 0);
    }

    /** 전액 감액한 청구를 취소하면 취소할 금액이 없어 원장에는 취소 거래가 없다. 문서로 판단해야 한다. */
    @Test
    void 전액_감액한_뒤_취소한_청구의_감액도_되돌릴_수_없다() {
        ReceivableId id = issued(10_000);
        MovementId credit = credited(id, 10_000);
        done(voidInvoice(effective(id), replacement(5_000, false)));
        assertThatThrownBy(() -> reverseCredit(id, credit, 1)).satisfies(is(ErrorCode.INVALID_STATE));
        assertAmounts(id, 5_000, 0, 0);
    }

    /** 같은 금액으로 재발행하면 채권 금액은 승인할 때와 같다. */
    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인한_뒤_청구가_취소되고_재발행되면_금액이_같아도_실행되지_않는다() {
        ReceivableId id = issued(10_000);
        Approval approved = approve(reverseCredit(id, credited(id, 3_000), 3_000));
        done(voidInvoice(effective(id), replacement(7_000, false)));
        assertAmounts(id, 7_000, 0, 0);
        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 7_000, 0, 0);
    }

    @Test
    void 감액이_아닌_거래나_다른_채권의_감액이나_0_이하는_되돌릴_수_없다() {
        ReceivableId id = issued(10_000);
        ReceivableId other = issued(10_000);
        MovementId origin = receivables.movements(id).getFirst().id();
        MovementId othersCredit = credited(other, 1_000);
        assertThatThrownBy(() -> reverseCredit(id, origin, 1)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> reverseCredit(id, othersCredit, 1)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> reverseCredit(other, othersCredit, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    private Money reversedTotal(ReceivableId id, MovementId credit) {
        return sum(receivables.movements(id).stream().filter(movement -> credit.equals(movement.reverses()))
                .map(Movement::amount).toList());
    }
}
