package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;

/** 운영자의 추가 청구(Q41). */
@IntegrationTest
class AddChargeTest extends AdjustmentFixture {

    @Test
    @TlaInvariant({"R02.R02_09_OnlyAdjustmentsChangeAmount", "R07.R07_01_InvoiceUnchanged"})
    void R02_09_확정한_금액은_추가_청구_문서와_거래로만_늘고_원본은_그대로다() {
        ReceivableId id = issued(10_000);
        Invoice original = documents(id).getFirst();
        Approval requested = addCharge(id, 2_000);
        assertAmounts(id, 10_000, 0, 0);

        Approval charged = done(requested);

        assertAmounts(id, 12_000, 0, 0);
        assertThat(documents(id)).hasSize(2).first().isEqualTo(original);
        Invoice note = documents(id).getLast();
        assertThat(note.kind()).isEqualTo(Invoice.Kind.DEBIT_NOTE);
        assertThat(note.amount()).isEqualTo(Money.won(2_000));
        assertThat(note.reason()).isEqualTo("누락된 이용료");
        assertThat(posted(charged, id)).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.ADD_CHARGE);
            assertThat(movement.invoiceId()).isEqualTo(note.id());
            assertThat(movement.reverses()).isNull();
        });
        assertThat(events(charged)).containsExactlyInAnyOrder("INVOICE_ADJUSTED", "RECEIVABLE_ADJUSTED");
        assertThat(adjusted(charged)).isEqualTo("ADD_CHARGE:2000");
    }

    /** 명세의 reexecute: 같은 승인을 두 번 실행한다. */
    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인_하나로_한_번만_반영된다() {
        ReceivableId id = issued(10_000);
        Approval charged = done(addCharge(id, 2_000));
        assertThatThrownBy(() -> execute(charged.id())).satisfies(is(ErrorCode.NOT_APPROVED));
        assertAmounts(id, 12_000, 0, 0);
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_같은_금액을_보고_승인한_추가_청구들을_동시에_실행해도_하나만_반영된다() {
        ReceivableId id = issued(10_000);
        List<Approval> approved = IntStream.range(0, 4).mapToObj(i -> approve(addCharge(id, 2_000))).toList();
        List<ApprovalStatus> results = executeTogether(approved);
        assertThat(results).containsOnlyOnce(ApprovalStatus.EXECUTED);
        assertThat(results).filteredOn(ApprovalStatus.STALE::equals).hasSize(3);
        assertAmounts(id, 12_000, 0, 0);
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인한_뒤_금액이_바뀌면_실행되지_않는다() {
        ReceivableId id = issued(10_000);
        Approval approved = approve(addCharge(id, 2_000));
        paid(id, 10_000, 10_000);
        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 10_000, 10_000, 0);
    }

    @Test
    void 자기가_요청한_감액_정정과_추가_청구는_승인할_수_없다() {
        var both = new Actor("kim", Set.of(Role.FINANCE_OPERATOR, Role.APPROVER), null);
        ReceivableId id = issued(10_000);
        var credit = credited(id, 3_000);
        for (Approval requested : List.of(addCharge(id, 2_000), reverseCredit(id, credit, 3_000))) {
            assertThatThrownBy(() -> approvals.approve(requested.id(), "확인", key(), both)).satisfies(is(ErrorCode.FORBIDDEN));
            assertThatThrownBy(() -> execute(requested.id())).satisfies(is(ErrorCode.NOT_APPROVED));
        }
        assertAmounts(id, 7_000, 0, 0);
    }

    @Test
    void 취소된_청구에는_더_청구할_수_없고_재발행한_뒤에는_할_수_있다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        Approval approved = approve(addCharge(id, 2_000));
        done(voidInvoice(original));
        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertThatThrownBy(() -> addCharge(id, 2_000)).satisfies(is(ErrorCode.INVALID_STATE));

        done(reissue(original, 9_000));
        done(addCharge(id, 2_000));
        assertAmounts(id, 11_000, 0, 0);
    }

    @Test
    void 금액이_0_이하면_요청할_수_없다() {
        ReceivableId id = issued(10_000);
        assertThatThrownBy(() -> addCharge(id, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> addCharge(id, -1)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }
}
