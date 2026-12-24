package com.example.subscription.common;

/** 원화 금액. 1원 단위 정수이고, 차감처럼 줄어드는 금액은 음수다. */
public record Money(long amount) implements Comparable<Money> {

    public static final Money ZERO = new Money(0);

    public static Money won(long amount) {
        return new Money(amount);
    }

    public Money plus(Money other) {
        return new Money(Math.addExact(amount, other.amount));
    }

    public Money minus(Money other) {
        return new Money(Math.subtractExact(amount, other.amount));
    }

    public Money negate() {
        return new Money(Math.negateExact(amount));
    }

    public Money min(Money other) {
        return amount <= other.amount ? this : other;
    }

    public Money max(Money other) {
        return amount >= other.amount ? this : other;
    }

    /** 이 금액 × numerator ÷ denominator. 0.5원 이상이면 올린다(Q18). 0 이상의 금액에만 쓴다. */
    public Money multiplyRoundHalfUp(long numerator, long denominator) {
        if (amount < 0 || numerator < 0 || denominator <= 0) {
            throw new IllegalArgumentException("0 이상의 금액과 비율만 계산한다");
        }
        long product = Math.multiplyExact(amount, numerator);
        long quotient = product / denominator;
        long remainder = product % denominator;
        return new Money(remainder >= denominator - remainder ? Math.addExact(quotient, 1) : quotient);
    }

    // isXxx로 이름 지으면 JSON에 필드로 나간다.
    public boolean positive() {
        return amount > 0;
    }

    public boolean negative() {
        return amount < 0;
    }

    public boolean zero() {
        return amount == 0;
    }

    @Override
    public int compareTo(Money other) {
        return Long.compare(amount, other.amount);
    }
}
