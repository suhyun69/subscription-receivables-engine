package com.example.subscription.payment.adapter.pg;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.Money;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.application.port.PaymentProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 가짜 결제사(A06). 같은 요청 번호는 한 번만 처리하고 조회할 수 있다. 기록은 메모리에만 있다.
 * 실수로 운영에 쓰이지 않게 {@code receivables.payment-provider=fake}일 때만 등록한다.
 */
@Component
@ConditionalOnProperty(name = "receivables.payment-provider", havingValue = "fake")
public class FakePaymentProvider implements PaymentProvider {

    /** 다음 요청에 보일 반응. */
    public enum Behavior {
        APPROVE,
        DECLINE_TRANSIENT,
        DECLINE_LIMIT,
        DECLINE_METHOD,
        /** 처리했지만 응답이 사라진다. 조회하면 결과가 나온다. */
        APPROVE_THEN_LOSE_RESPONSE,
        DECLINE_THEN_LOSE_RESPONSE,
        /** 요청이 결제사에 닿지 않는다. */
        LOSE_REQUEST,
        /** 받았지만 처리 중이다. {@link #finish}를 부를 때까지 조회해도 알 수 없다. */
        KEEP_PROCESSING
    }

    private record Entry(Object request, Money amount, Result result) {
    }

    private final BusinessTime time;
    private final Queue<Behavior> next = new ArrayDeque<>();
    private final Map<String, Entry> entries = new HashMap<>();

    public FakePaymentProvider(BusinessTime time) {
        this.time = time;
    }

    /** 앞으로 들어올 새 요청의 반응을 순서대로 정한다. 정하지 않은 요청은 승인한다. */
    public synchronized void willRespond(Behavior... behaviors) {
        next.addAll(java.util.List.of(behaviors));
    }

    /** 처리 중이거나 거절했던 요청({@code charge:번호}, {@code refund:번호})을 뒤늦게 승인한다. 결제사가 결과를 바로잡는 경우도 이것으로 만든다. */
    public synchronized Result.Succeeded finish(String requestKey) {
        Entry entry = entries.get(requestKey);
        if (entry == null) {
            throw new IllegalArgumentException("받은 적이 없는 요청이다: " + requestKey);
        }
        var succeeded = approve(entry.amount());
        entries.put(requestKey, new Entry(entry.request(), entry.amount(), succeeded));
        return succeeded;
    }

    /** 승인한 요청의 수. 결제와 환불을 함께 센다. */
    public synchronized long approvedCount() {
        return entries.values().stream().filter(entry -> entry.result() instanceof Result.Succeeded).count();
    }

    public synchronized void reset() {
        next.clear();
        entries.clear();
    }

    @Override
    public String code() {
        return "fake";
    }

    @Override
    public String merchantId() {
        return "fake-merchant";
    }

    @Override
    public Result charge(ChargeRequest request) {
        return accept("charge:" + request.requestKey(), request, request.amount());
    }

    @Override
    public Result findCharge(String requestKey) {
        return find("charge:" + requestKey);
    }

    @Override
    public Result refund(RefundRequest request) {
        return accept("refund:" + request.requestKey(), request, request.amount());
    }

    @Override
    public Result findRefund(String requestKey) {
        return find("refund:" + requestKey);
    }

    private synchronized Result accept(String key, Object request, Money amount) {
        Entry known = entries.get(key);
        if (known != null) {
            if (!known.request().equals(request)) {
                throw new IllegalStateException("같은 요청 번호에 내용이 다르다: " + key);
            }
            return known.result();
        }
        Behavior behavior = next.isEmpty() ? Behavior.APPROVE : next.remove();
        if (behavior == Behavior.LOSE_REQUEST) {
            return new Result.Unknown("연결이 끊겼다");
        }
        Result result = switch (behavior) {
            case APPROVE, APPROVE_THEN_LOSE_RESPONSE -> approve(amount);
            case DECLINE_TRANSIENT, DECLINE_THEN_LOSE_RESPONSE -> new Result.Declined(FailureClass.TRANSIENT, "일시적 장애");
            case DECLINE_LIMIT -> new Result.Declined(FailureClass.LIMIT_EXCEEDED, "한도 초과");
            case DECLINE_METHOD -> new Result.Declined(FailureClass.METHOD_INVALID, "만료된 카드");
            case KEEP_PROCESSING -> new Result.Unknown("처리 중");
            case LOSE_REQUEST -> throw new AssertionError();
        };
        entries.put(key, new Entry(request, amount, result));
        boolean lost = behavior == Behavior.APPROVE_THEN_LOSE_RESPONSE || behavior == Behavior.DECLINE_THEN_LOSE_RESPONSE;
        return lost ? new Result.Unknown("응답이 없다") : result;
    }

    private synchronized Result find(String key) {
        Entry entry = entries.get(key);
        return entry == null ? new Result.NotReceived() : entry.result();
    }

    private Result.Succeeded approve(Money amount) {
        return new Result.Succeeded("txn-" + UUID.randomUUID(), amount, time.now());
    }
}
