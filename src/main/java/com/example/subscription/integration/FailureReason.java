package com.example.subscription.integration;

import com.example.subscription.common.BusinessException;
import com.example.subscription.integration.delivery.DeliveryFailedException;

/** 담당자에게 보일 실패 사유. 예상하지 못한 예외의 메시지에는 개인정보나 비밀 값이 섞일 수 있어 이름만 남긴다. */
public final class FailureReason {

    private static final int MAX_LENGTH = 500;

    private FailureReason() {
    }

    public static String of(RuntimeException e) {
        boolean written = e instanceof DeliveryFailedException || e instanceof BusinessException;
        String reason = written && e.getMessage() != null ? e.getMessage() : "예상하지 못한 오류: " + e.getClass().getSimpleName();
        // PostgreSQL은 NUL 문자를 저장하지 못한다. 사유 때문에 실패 기록이 사라지면 안 된다.
        String storable = reason.replace("\0", "");
        return storable.length() <= MAX_LENGTH ? storable : storable.substring(0, MAX_LENGTH);
    }
}
