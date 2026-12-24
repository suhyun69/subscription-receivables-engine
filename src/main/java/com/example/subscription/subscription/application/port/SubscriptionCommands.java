package com.example.subscription.subscription.application.port;

import java.time.LocalDate;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;

/** 다른 모듈의 거래에 참여해 구독을 바꾼다. */
public interface SubscriptionCommands {

    /** 회차를 확정했음을 반영하고 다음 회차로 넘어간다. 예상한 회차 번호가 아니면 거부한다. */
    void advanceCycle(OperationContext context, SubscriptionId id, int finalizedCycleNumber, LocalDate nextServiceStart);

    /**
     * 요금제를 바로 올린다(Q12). 확인한 예상 결과와 지금 계산한 결과가 다르면
     * {@link ErrorCode#PREVIEW_STALE}로 거부한다(Q30). 차액의 추가 청구는 부르는 쪽이 같은 거래에서 한다.
     */
    AppliedUpgrade applyUpgradeNow(OperationContext context, SubscriptionId id, PlanVersionId target,
            String previewDigest, String consentRef);

    /** @param from 새 요금제가 적용되는 날 */
    record AppliedUpgrade(ChangeId changeId, SubscriptionTerm previous, SubscriptionTerm current, LocalDate from) {
    }

    /** 재시도가 모두 실패해 이용을 정지한다(Q07). 이용 중이 아니면 아무것도 하지 않는다. */
    void suspendForArrears(OperationContext context, SubscriptionId id);

    /**
     * 미납으로 정지된 구독을 푼다(Q07). 미수를 모두 냈는지는 부르는 쪽이 확인한다.
     * 운영자가 정지했거나 정지 상태가 아니면 아무것도 하지 않는다. 푼 날이 새 청구 기준일이 된다.
     */
    void restoreAfterArrears(OperationContext context, SubscriptionId id);
}
