package com.example.subscription.finance.application.port;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;

/** 승인 요청, 결정, 실행. 각 메서드가 거래 하나다. */
public interface Approvals {

    /** 승인을 요청한다. 재무 담당자만 할 수 있다. */
    Approval request(ApprovalType type, CustomerId customerId, UUID targetId, Object proposal,
            String reason, String requestKey, Actor actor);

    /** 승인한다. 요청자가 아닌 승인자만 할 수 있다. 근거가 바뀌었으면 {@link ApprovalStatus#STALE}이 된다. */
    Approval approve(ApprovalId id, String reason, String requestKey, Actor actor);

    Approval reject(ApprovalId id, String reason, String requestKey, Actor actor);

    /** 요청자가 결정 전에 거둔다. */
    Approval cancel(ApprovalId id, String requestKey, Actor actor);

    /**
     * 승인된 내용을 한 번 실행한다. 근거가 바뀌었으면 실행하지 않고 {@link ApprovalStatus#STALE}을 돌려준다.
     */
    Approval execute(ApprovalId id, String requestKey, Actor actor);

    Approval get(ApprovalId id);

    List<Approval> findByStatus(ApprovalStatus status, int limit);
}
