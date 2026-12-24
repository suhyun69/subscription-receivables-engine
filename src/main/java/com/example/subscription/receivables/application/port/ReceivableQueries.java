package com.example.subscription.receivables.application.port;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;

/** 채권의 조회. 금액을 정하는 처리는 고객 락을 잡은 거래 안에서 읽는다. */
public interface ReceivableQueries {

    Receivable get(ReceivableId id);

    /** 백업에서 복원해 사라진 채권을 가려낼 때 쓴다(Q56). */
    boolean exists(ReceivableId id);

    Optional<Receivable> findByCycle(CycleId cycleId);

    /** 미수잔액이 있는 채권. 납부기한이 오래된 것부터다(Q20). */
    List<Receivable> outstandingOf(CustomerId customerId);

    /** 이 구독의 미수잔액 합. */
    Money outstandingTotal(SubscriptionId subscriptionId);

    List<Movement> movements(ReceivableId id);

    /**
     * 과거 기준일의 잔액(R08-03, Q24). 저장된 잔액이 아니라 기록의 합으로 계산한다. 같은 것을 다시 물었을 때
     * 답이 바뀌지 않도록 이 고객의 진행 중인 거래가 끝나기를 기다린다. 읽기 전용 트랜잭션에서는 부를 수 없다.
     *
     * @param asOf    이 날짜까지 귀속된 기록만
     * @param knownAt 이 시각까지 저장된 기록만. "그날 알고 있던 잔액"이면 그날의 끝, "지금 아는 잔액"이면 현재
     */
    Money balanceAsOf(ReceivableId id, LocalDate asOf, Instant knownAt);
}
