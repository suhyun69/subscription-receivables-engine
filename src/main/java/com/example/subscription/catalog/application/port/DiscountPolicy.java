package com.example.subscription.catalog.application.port;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;

/**
 * 할인 정책. 정률을 먼저, 정액을 나중에 적용한다(Q17).
 *
 * @param percent     정률 할인(0~100)
 * @param fixedAmount 정액 할인
 * @param cycles      처음 몇 회차까지 할인하는가. {@code null}이면 계속
 */
public record DiscountPolicy(int percent, Money fixedAmount, Integer cycles) {

    public DiscountPolicy {
        if (percent < 0 || percent > 100 || fixedAmount.negative() || (cycles != null && cycles < 1)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "할인 정책의 값이 범위를 벗어났다");
        }
    }
}
