package com.example.subscription.subscription.application;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.PlanVersionId;

/**
 * 바꾸려는 내용. 즉시 바꿀 수 있는 것은 업그레이드와 재개뿐이다(Q12, Q14).
 *
 * @param planVersionId 요금제 변경이 아니면 {@code null}
 * @param anchorDay     청구 기준일 변경이 아니면 {@code null}
 */
public record ChangeRequest(ChangeType type, ChangeTiming timing, PlanVersionId planVersionId, Integer anchorDay) {

    public ChangeRequest {
        if (type == null || timing == null
                || (type == ChangeType.PLAN) != (planVersionId != null)
                || (type == ChangeType.ANCHOR_DAY) != (anchorDay != null)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "변경의 종류에 맞는 내용이 있어야 한다");
        }
        if (anchorDay != null && (anchorDay < 1 || anchorDay > 31)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "청구 기준일은 1~31이어야 한다");
        }
        boolean allowed = switch (type) {
            case PLAN -> true;
            case RESUME -> timing == ChangeTiming.IMMEDIATE;
            case CANCEL, PAUSE, ANCHOR_DAY -> timing == ChangeTiming.NEXT_CYCLE;
        };
        if (!allowed) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "이 변경은 이 시점에 적용할 수 없다: " + type + ", " + timing);
        }
    }
}
