package com.example.subscription.billing.application.port;

import java.util.List;
import java.util.Map;

import com.example.subscription.common.Money;

/**
 * 계산한 금액과 근거. {@code total}은 항목의 합이다.
 *
 * @param input 계산에 쓴 값. 확정하면 산정 근거로 저장한다
 */
public record PricedCharge(Money total, List<InvoiceLine> lines, Map<String, Object> input) {

    public PricedCharge {
        lines = List.copyOf(lines);
        input = Map.copyOf(input);
        Money sum = lines.stream().map(InvoiceLine::amount).reduce(Money.ZERO, Money::plus);
        if (!sum.equals(total) || total.negative()) {
            throw new IllegalArgumentException("금액은 항목의 합이고 0원 이상이어야 한다: " + total + ", " + sum);
        }
    }
}
