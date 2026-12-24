package com.example.subscription.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import org.junit.jupiter.api.Test;

class CollectionCaseTest {

    private static final LocalDate DAY = LocalDate.of(2026, 3, 2);
    private static final List<Integer> RETRIES = List.of(1, 3, 7);

    private final CollectionCase created = CollectionCase.scheduled(ReceivableId.newId(), CustomerId.newId(),
            PolicyVersionId.newId(), DAY, 3);

    @Test
    void 재시도는_첫_결제일에서_1_3_7일_뒤이고_모두_네_번이다() {
        CollectionCase collection = created;
        var days = new ArrayList<LocalDate>();
        LocalDate last = null;
        for (var next = collection.nextSlot(RETRIES, null); next.isPresent(); next = collection.nextSlot(RETRIES, last)) {
            last = next.get();
            days.add(last);
            collection = collection.sent();
        }
        assertThat(days).containsExactly(DAY, DAY.plusDays(1), DAY.plusDays(3), DAY.plusDays(7));
        assertThat(collection.remainingAttempts()).isZero();
    }

    @Test
    void 여러_번_밀린_재시도는_한_번만_하고_다음_예정일로_넘어간다() {
        CollectionCase once = created.sent();
        assertThat(once.nextSlot(RETRIES, DAY)).contains(DAY.plusDays(1));
        // 4일에 늦게 보냈으면 1일과 3일 뒤의 재시도는 지나간 것이다.
        assertThat(once.sent().nextSlot(RETRIES, DAY.plusDays(4))).contains(DAY.plusDays(7));
        assertThat(once.sent().nextSlot(RETRIES, DAY.plusDays(8))).isEmpty();
    }

    @Test
    void 결제수단이_바뀌면_지난_예정일은_건너뛴다() {
        CollectionCase once = created.sent();
        assertThat(once.upcomingSlot(RETRIES, DAY, DAY.plusDays(2))).contains(DAY.plusDays(3));
        assertThat(once.upcomingSlot(RETRIES, DAY, DAY.plusDays(8))).isEmpty();
    }

    @Test
    void 다시_시작해도_보낸_횟수는_줄지_않는다() {
        CollectionCase restarted = created.sent().closed().startingOn(DAY.plusDays(20));
        assertThat(restarted.attemptsSent()).isEqualTo(1);
        assertThat(restarted.status()).isEqualTo(CollectionStatus.SCHEDULED);
        assertThat(restarted.nextAttemptOn()).isEqualTo(DAY.plusDays(20));

        CollectionCase used = created.sent().sent().sent().sent().closed().startingOn(DAY.plusDays(20));
        assertThat(used.status()).isEqualTo(CollectionStatus.EXHAUSTED);
        assertThat(used.nextAttemptOn()).isNull();
    }

    @Test
    void 받을_돈이_없어진_뒤_새로_청구해야_회수를_다시_한다() {
        assertThat(history(MovementKind.ORIGIN, 10)).isFalse();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.ALLOCATE, 4)).isFalse();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.ALLOCATE, 0)).isTrue();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.ALLOCATE, 0, MovementKind.UNALLOCATE, 10)).isTrue();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.WRITE_OFF, 0, MovementKind.REVERSE_WRITE_OFF, 10)).isTrue();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.ALLOCATE, 0, MovementKind.ADD_CHARGE, 5)).isFalse();
        assertThat(history(MovementKind.ORIGIN, 10, MovementKind.CREDIT, 0, MovementKind.REVERSE_CREDIT, 5)).isFalse();
    }

    @Test
    void 한_거래에서_취소하고_재발행하면_중간의_0원은_회수가_끝난_것이_아니다() {
        var first = OperationId.newId();
        var second = OperationId.newId();
        assertThat(CollectionHistory.finished(List.of(movement(first, 1, MovementKind.ORIGIN, 10),
                movement(second, 2, MovementKind.VOID, 0), movement(second, 3, MovementKind.REISSUE_CHARGE, 8)))).isFalse();
    }

    /** @param kindsAndBalances 변동 종류와 그 뒤의 잔액. 변동마다 다른 거래다 */
    private static boolean history(Object... kindsAndBalances) {
        var movements = new ArrayList<Movement>();
        for (int i = 0; i < kindsAndBalances.length; i += 2) {
            movements.add(movement(OperationId.newId(), i / 2 + 1, (MovementKind) kindsAndBalances[i],
                    (Integer) kindsAndBalances[i + 1]));
        }
        return CollectionHistory.finished(movements);
    }

    private static Movement movement(OperationId operation, int seq, MovementKind kind, long balanceAfter) {
        return new Movement(MovementId.newId(), ReceivableId.newId(), seq, operation, kind, Money.won(1),
                Money.won(balanceAfter), null, null, null, null, DAY, DAY, Instant.EPOCH);
    }
}
