package com.example.subscription.finance.refund;

/** 환불의 진행 상태(TD-10.3). */
public enum RefundStatus {
    /** 승인받아 금액을 묶었고 아직 보내지 않았다. */
    REQUESTED,
    /** 보내기로 저장했다. 실제로 보냈는지는 응답이 와야 안다. */
    DISPATCHING,
    /** 결과를 모른다. 확인될 때까지 금액을 묶어 둔다(Q10). */
    UNKNOWN,
    SUCCEEDED,
    /** 결제사가 환불하지 않았고 앞으로도 하지 않는다고 확인했다. */
    FAILED;

    boolean unresolved() {
        return this != SUCCEEDED && this != FAILED;
    }
}
