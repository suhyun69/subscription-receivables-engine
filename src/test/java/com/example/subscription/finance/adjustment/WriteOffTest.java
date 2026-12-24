package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.MovementId;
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
class WriteOffTest extends AdjustmentFixture {

    @Test
    @TlaInvariant("R07.R07_05_WriteOffApprovedWithinBalance")
    void R07_05_승인된_금액만_상각하고_자동_회수를_중단한다() {
        ReceivableId id = issued(10_000);
        paid(id, 4_000, 4_000);

        Approval requested = writeOff(id, 6_000);
        assertAmounts(id, 10_000, 4_000, 0);
        Approval executed = done(requested);

        assertAmounts(id, 10_000, 4_000, 6_000);
        assertThat(receivables.get(id).state()).isEqualTo(CollectionState.CLOSED_WRITTEN_OFF);
        assertThat(posted(executed, id)).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.WRITE_OFF);
            assertThat(movement.amount()).isEqualTo(Money.won(-6_000));
            assertThat(movement.reason()).isEqualTo("회수 불가");
        });
        assertThat(documents(id)).hasSize(1);
        assertThat(events(executed)).containsExactlyInAnyOrder("RECEIVABLE_WRITTEN_OFF", "RECEIVABLE_SETTLED");
        verify(collection).stop(any(), eq(id), eq("회수 불가"));
    }

    /** 명세의 staleapproval: 승인한 뒤 돈이 들어와 미수잔액이 상각액보다 작아진다. */
    @Test
    @TlaInvariant("R07.R07_05_WriteOffApprovedWithinBalance")
    void R07_05_승인한_뒤_입금되면_상각하지_않는다() {
        ReceivableId id = issued(10_000);
        Approval approved = approve(writeOff(id, 10_000));
        paid(id, 5_000, 5_000);

        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);

        assertAmounts(id, 10_000, 5_000, 0);
        verify(collection, never()).stop(any(), any(), any());
    }

    @Test
    @TlaInvariant("R07.R07_05_WriteOffApprovedWithinBalance")
    void R07_05_미수잔액보다_많거나_0_이하면_요청할_수_없다() {
        ReceivableId id = issued(10_000);
        paid(id, 4_000, 4_000);
        assertThatThrownBy(() -> writeOff(id, 6_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> writeOff(id, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    /** UAT-17. 받은 만큼 상각을 되돌린 뒤 충당한다(Q23). */
    @Test
    @TlaInvariant("R07.R07_06_ReversalWithinOriginal")
    void R07_06_UAT_17_상각한_뒤_일부를_회수해도_상각_이력이_남고_정정이_원래_거래를_가리킨다() {
        ReceivableId id = issued(10_000);
        MovementId writeOff = writtenOff(id, 10_000);
        ReceiptId receipt = paid(id, 2_000, 0);

        Approval reversed = done(reverseWriteOff(id, writeOff, 2_000));
        assertThat(posted(reversed, id)).singleElement().satisfies(movement -> {
            assertThat(movement.kind()).isEqualTo(MovementKind.REVERSE_WRITE_OFF);
            assertThat(movement.reverses()).isEqualTo(writeOff);
        });
        assertThat(events(reversed)).containsExactlyInAnyOrder("RECEIVABLE_ADJUSTED", "RECEIVABLE_REOPENED");
        allocated(receipt, id, 2_000);

        assertAmounts(id, 10_000, 2_000, 8_000);
        assertThat(unallocated(receipt)).isZero();
        assertThat(receivables.movements(id)).extracting(Movement::kind).containsExactly(MovementKind.ORIGIN,
                MovementKind.WRITE_OFF, MovementKind.REVERSE_WRITE_OFF, MovementKind.ALLOCATE);
        // 상각한 채권의 자동 회수는 다시 시작하지 않는다.
        verify(collection, never()).reopen(any(), any(), any(), any(), any());
    }

    /** 명세의 overreverse: 이미 되돌린 금액을 빼지 않고 다시 되돌린다. */
    @Test
    @TlaInvariant("R07.R07_06_ReversalWithinOriginal")
    void R07_06_정정액의_누계는_원래_상각을_넘을_수_없다() {
        ReceivableId id = issued(10_000);
        MovementId first = writtenOff(id, 3_000);
        writtenOff(id, 5_000);
        done(reverseWriteOff(id, first, 2_000));

        // 채권 전체의 상각은 6,000원 남았지만 이 상각에서는 1,000원만 남았다.
        assertThatThrownBy(() -> reverseWriteOff(id, first, 1_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        done(reverseWriteOff(id, first, 1_000));
        assertThatThrownBy(() -> reverseWriteOff(id, first, 1)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertAmounts(id, 10_000, 0, 5_000);
    }

    @Test
    @TlaInvariant("R07.R07_06_ReversalWithinOriginal")
    void R07_06_같은_상각을_되돌리는_승인_둘은_하나만_실행된다() {
        ReceivableId id = issued(10_000);
        MovementId writeOff = writtenOff(id, 3_000);
        Approval first = approve(reverseWriteOff(id, writeOff, 3_000));
        Approval second = approve(reverseWriteOff(id, writeOff, 3_000));
        assertThat(execute(first.id())).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(execute(second.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 10_000, 0, 0);
    }

    /** 다른 상각이 대신 늘어 채권의 상각액이 승인할 때와 같아져도, 이 상각에서 남은 금액이 다르면 실행하지 않는다. */
    @Test
    void 채권의_금액이_같아도_되돌릴_상각이_이미_줄었으면_다시_승인받는다() {
        ReceivableId id = issued(10_000);
        MovementId writeOff = writtenOff(id, 3_000);
        Approval approved = approve(reverseWriteOff(id, writeOff, 3_000));
        done(reverseWriteOff(id, writeOff, 1_000));
        done(writeOff(id, 1_000));
        assertAmounts(id, 10_000, 0, 3_000);

        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 10_000, 0, 3_000);
    }

    @Test
    void 상각이_아닌_거래나_다른_채권의_상각은_되돌릴_수_없다() {
        ReceivableId id = issued(10_000);
        ReceivableId other = issued(10_000);
        MovementId origin = receivables.movements(id).getFirst().id();
        MovementId othersWriteOff = writtenOff(other, 1_000);
        assertThatThrownBy(() -> reverseWriteOff(id, origin, 1)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> reverseWriteOff(id, othersWriteOff, 1)).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> reverseWriteOff(other, othersWriteOff, 0)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    private MovementId writtenOff(ReceivableId id, long amount) {
        return posted(done(writeOff(id, amount)), id).getFirst().id();
    }
}
