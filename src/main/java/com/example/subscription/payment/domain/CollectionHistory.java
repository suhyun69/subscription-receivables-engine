package com.example.subscription.payment.domain;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;

/**
 * 채권의 기록에서 회수가 이미 끝났는지 판단한다. 미수가 0원이 됐다고 알려 주는 신호가 따로 없어서, 끝난 회수가 아직
 * 닫히지 않은 채 충당 취소로 미수가 되살아나면 잔액만으로는 구분할 수 없다(Q39).
 */
public final class CollectionHistory {

    /** 자동결제를 다시 시작하는 변동(Q34, Q37, Q42). 충당 취소와 상각 취소는 아니다. */
    private static final Set<MovementKind> CHARGES = EnumSet.of(MovementKind.ORIGIN, MovementKind.ADD_CHARGE,
            MovementKind.REISSUE_CHARGE, MovementKind.REVERSE_CREDIT);

    private CollectionHistory() {
    }

    /**
     * 미수가 0원이 된 뒤 새로 청구한 것이 없는가. 한 거래의 중간 잔액은 보지 않는다.
     *
     * @param movements 기록한 순서
     */
    public static boolean finished(List<Movement> movements) {
        boolean finished = false;
        boolean charged = false;
        for (int i = 0; i < movements.size(); i++) {
            Movement movement = movements.get(i);
            charged |= CHARGES.contains(movement.kind());
            boolean lastOfOperation = i + 1 == movements.size()
                    || !movements.get(i + 1).operationId().equals(movement.operationId());
            if (lastOfOperation) {
                finished = movement.balanceAfter().zero() || (finished && !charged);
                charged = false;
            }
        }
        return finished;
    }
}
