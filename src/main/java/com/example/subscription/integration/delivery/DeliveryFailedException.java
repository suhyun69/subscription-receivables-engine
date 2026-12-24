package com.example.subscription.integration.delivery;

/** 외부에 전달하지 못했거나 전달됐는지 확인하지 못했다. 메시지는 담당자 목록에 그대로 보이므로 비밀 값과 개인정보를 넣지 않는다. */
public class DeliveryFailedException extends RuntimeException {

    public DeliveryFailedException(String reason) {
        super(reason);
    }

    public DeliveryFailedException(String reason, Throwable cause) {
        super(reason, cause);
    }
}
