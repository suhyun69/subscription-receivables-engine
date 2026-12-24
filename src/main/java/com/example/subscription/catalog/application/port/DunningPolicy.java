package com.example.subscription.catalog.application.port;

import java.util.List;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;

/**
 * 회수 정책(Q06).
 *
 * @param retryAfterDays 최초 결제 예정일에서 며칠 뒤에 재시도하는가. 기본은 1, 3, 7이다
 */
public record DunningPolicy(List<Integer> retryAfterDays) {

    public DunningPolicy {
        retryAfterDays = List.copyOf(retryAfterDays);
        int previous = 0;
        for (int days : retryAfterDays) {
            if (days <= previous) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "재시도 간격은 1일 이상이고 점점 커져야 한다");
            }
            previous = days;
        }
    }
}
