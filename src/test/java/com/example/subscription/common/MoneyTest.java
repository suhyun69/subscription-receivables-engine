package com.example.subscription.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MoneyTest {

    @ParameterizedTest
    @CsvSource({"10000,15,28,5357", "1,1,2,1", "1,49,100,0", "3,1,2,2", "100,1,3,33", "200,1,3,67", "10000,31,31,10000", "0,1,2,0"})
    void 비율을_곱하고_반_이상이면_올린다(long amount, long numerator, long denominator, long expected) {
        assertThat(Money.won(amount).multiplyRoundHalfUp(numerator, denominator)).isEqualTo(Money.won(expected));
    }

    @Test
    void 넘치면_조용히_틀리지_않고_실패한다() {
        assertThatThrownBy(() -> Money.won(Long.MAX_VALUE).plus(Money.won(1))).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.won(Long.MAX_VALUE).multiplyRoundHalfUp(2, 1)).isInstanceOf(ArithmeticException.class);
    }
}
