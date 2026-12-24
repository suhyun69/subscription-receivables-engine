package com.example.subscription.integration.delivery;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.common.tla.TlaConstant;
import com.example.subscription.integration.FailureReason;
import com.example.subscription.integration.delivery.DeliveryStore.Lease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 저장된 업무 결과를 외부로 보낸다. 가져가기, 외부 호출, 결과 저장이 각각 따로 저장된다.
 *
 * <p>보낸 뒤 결과를 저장하기 전에 죽으면 임대가 끝난 뒤 같은 이벤트 번호로 다시 보낸다(명세의 DeliverAckLost).
 */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    /** 이 횟수만큼 실패하면 담당자 목록에 올린다(Q26). */
    @TlaConstant("R06.MaxTries")
    static final int MAX_TRIES = 5;

    /** 가져간 프로세스가 죽었다고 보기까지의 시간. */
    static final Duration LEASE = Duration.ofMinutes(5);

    /** 1~4번째 실패 뒤에 기다리는 시간. */
    static final List<Duration> RETRY_AFTER =
            List.of(Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofHours(6));

    private final DeliveryStore store;
    private final BusinessTime time;
    private final Map<Destination, DeliveryChannel> channels = new EnumMap<>(Destination.class);

    OutboxDispatcher(DeliveryStore store, BusinessTime time, List<DeliveryChannel> channels) {
        this.store = store;
        this.time = time;
        channels.forEach(channel -> this.channels.put(channel.destination(), channel));
    }

    @Scheduled(fixedDelay = 5_000)
    public void sendToExternalSystem() {
        sendDue(Destination.EXTERNAL_SYSTEM);
    }

    @Scheduled(fixedDelay = 5_000)
    public void notifyCustomers() {
        sendDue(Destination.CUSTOMER_NOTIFICATION);
    }

    /** 한 건씩 가져간다. 미리 여러 건을 가져가면 앞 건이 늦을 때 뒤 건의 임대가 끝난다. */
    private void sendDue(Destination destination) {
        DeliveryChannel channel = channels.get(destination);
        if (!channel.available()) {
            return;
        }
        while (true) {
            Instant now = time.now();
            var lease = store.claim(destination, now, now.plus(LEASE));
            if (lease.isEmpty()) {
                return;
            }
            send(channel, lease.get());
        }
    }

    private void send(DeliveryChannel channel, Lease lease) {
        Runnable record;
        try {
            record = channel.deliver(lease.event());
        } catch (RuntimeException e) {
            failed(lease, e);
            return;
        }
        delivered(lease, record);
    }

    @TlaAction("R06.Deliver")
    private void delivered(Lease lease, Runnable record) {
        store.acknowledge(lease, time.now(), record);
    }

    /** 전달의 상태만 바꾼다. 금액과 업무 결과는 건드리지 않는다(R06-05). */
    @TlaAction("R06.DeliveryFails")
    private void failed(Lease lease, RuntimeException e) {
        boolean last = lease.failures() + 1 >= MAX_TRIES;
        Instant now = time.now();
        Instant next = last ? now : now.plus(RETRY_AFTER.get(lease.failures()));
        boolean saved = store.fail(lease, last ? DeliveryStatus.DEAD : DeliveryStatus.PENDING, next, FailureReason.of(e));
        log.warn("외부 전달 실패: 이벤트 {} 대상 {} {}번째{}", lease.event().eventId(), lease.destination(), lease.failures() + 1,
                saved ? "" : " (임대가 끝나 기록하지 않음)", e);
    }
}
