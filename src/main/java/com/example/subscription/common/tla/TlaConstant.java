package com.example.subscription.common.tla;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 명세의 상수에 해당하는 필드, 메서드, 타입에 붙인다. 값은 {@code "R04.MaxRetry"}처럼 요구사항 번호와 명세의 이름이다. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.TYPE, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
public @interface TlaConstant {

    String[] value();
}
