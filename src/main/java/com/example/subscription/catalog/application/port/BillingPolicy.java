package com.example.subscription.catalog.application.port;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;

/**
 * 청구 정책(Q08).
 *
 * @param dueAfterDays 청구일에서 며칠 뒤가 납부기한인가. 기본은 7이다
 */
public record BillingPolicy(int dueAfterDays) {

    public BillingPolicy {
        if (dueAfterDays < 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "납부기한은 청구일보다 빠를 수 없다");
        }
    }
}
