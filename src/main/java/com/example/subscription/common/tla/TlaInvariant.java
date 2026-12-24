package com.example.subscription.common.tla;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 불변식이나 시간 속성을 확인하는 테스트에 붙인다. 값은 {@code "R08.R08_01_BalanceEquation"}처럼 요구사항 번호와 명세의 이름이다. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD})
public @interface TlaInvariant {

    String[] value();
}
