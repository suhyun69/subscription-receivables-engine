package com.example.subscription.common.tla;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 명세의 액션 하나를 구현한 메서드에 붙인다. 값은 {@code "R07.RunCredit"}처럼 요구사항 번호와 명세의 이름이다. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD})
public @interface TlaAction {

    String[] value();
}
