package com.example.subscription.payment.application;

/** 다른 처리가 먼저 끝나 할 일이 없다. 거래를 저장하지 않고 끝낸다. */
class NothingToDo extends RuntimeException {

    NothingToDo(String message) {
        super(message, null, false, false);
    }
}
