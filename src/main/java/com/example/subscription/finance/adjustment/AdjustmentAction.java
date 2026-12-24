package com.example.subscription.finance.adjustment;

import com.example.subscription.finance.application.port.ApprovedAction;

/** 채권 금액을 고치는 승인 거래. */
interface AdjustmentAction<P> extends ApprovedAction<P> {

    /** 지금 실행하면 바뀌는 금액. 지금 금액으로는 할 수 없는 내용이면 거부한다. */
    AdjustmentEffect effect(P proposal);
}
