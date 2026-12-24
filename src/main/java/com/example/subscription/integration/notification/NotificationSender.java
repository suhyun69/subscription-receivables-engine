package com.example.subscription.integration.notification;

import com.example.subscription.integration.delivery.DeliveryFailedException;
import com.example.subscription.integration.delivery.OutboxDispatcher;

/**
 * 고객 안내를 보내는 발송사. 발송사가 정해지면 빈으로 구현한다. 빈이 없으면 보내지 않고 대기로 남긴다.
 * 이 서비스는 고객의 연락처를 갖고 있지 않으므로 구현이 고객 번호로 받을 곳을 찾는다.
 *
 * <p>DB 트랜잭션 밖에서 불리고, 같은 안내로 여러 번 불릴 수 있다. 응답 제한 시간은 {@link OutboxDispatcher}의
 * 임대 시간(5분)보다 짧아야 한다.
 */
public interface NotificationSender {

    /** 보내는 방법. 예: {@code SMS} */
    String channel();

    /** 발송사가 받았다고 확인했을 때만 돌아온다. 확인하지 못했으면 {@link DeliveryFailedException}을 던진다. */
    void send(Notice notice);
}
