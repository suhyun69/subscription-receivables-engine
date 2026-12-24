package com.example.subscription.finance.application.port;

/** 거래 안에서 하는 일. 고객 락을 잡은 뒤에 불리므로 필요한 값은 여기서 다시 읽는다. */
@FunctionalInterface
public interface OperationWork<T> {

    T run(OperationContext context);
}
