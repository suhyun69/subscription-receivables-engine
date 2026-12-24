package com.example.subscription.billing.application.port;

import com.example.subscription.common.Money;

/**
 * 산정 항목.
 *
 * @param quantityDays    일할 계산한 제공 일수. 일할이 아니면 {@code null}
 * @param denominatorDays 기준이 되는 한 달의 일수. 일할이 아니면 {@code null}
 */
public record InvoiceLine(Type type, Money amount, Integer quantityDays, Integer denominatorDays, String description) {

    public enum Type { PLAN_FEE, PERCENT_DISCOUNT, FIXED_DISCOUNT, UPGRADE_DIFFERENCE, ADJUSTMENT }
}
