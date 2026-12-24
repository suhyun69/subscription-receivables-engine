package com.example.subscription.payment.application;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.payment.application.PaymentTransactions.Evidence;
import com.example.subscription.payment.application.PaymentTransactions.Learned;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.application.port.PaymentProvider.ChargeRequest;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 결제의 준비, 전송, 결과 확인을 잇는다. 결제사는 트랜잭션 밖에서만 부른다.
 *
 * <p>어느 단계에서 죽어도 다음 실행이 저장된 상태에서 이어 간다. 준비만 했으면 다시 확인하고 보내고, 보내기로
 * 저장했으면 조회해서 결과를 알아낸다.
 */
@Service
public class PaymentProcessor {

    /** 웹훅으로 온 결과를 반영했는가. */
    public enum Received { REFLECTED, NEEDS_REVIEW, STILL_UNKNOWN }

    private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);

    /** 보낸 프로세스가 아직 응답을 기다리고 있을 시간. 이보다 오래 보내는 중이면 그 프로세스가 죽은 것으로 본다. */
    static final Duration RESPONSE_WAIT = Duration.ofMinutes(5);
    private static final int PAGE = 100;

    private final PaymentStore store;
    private final PaymentTransactions transactions;
    private final PaymentProvider provider;
    private final ExternalRequestGate gate;
    private final BusinessTime time;

    PaymentProcessor(PaymentStore store, PaymentTransactions transactions, PaymentProvider provider, ExternalRequestGate gate,
            BusinessTime time) {
        this.store = store;
        this.transactions = transactions;
        this.provider = provider;
        this.gate = gate;
        this.time = time;
    }

    /** 결제일이 된 회수를 모두 결제한다. 준비한 뒤 죽어 남은 결제부터 보낸다. */
    public void collectDue() {
        if (!gate.isOpen()) {
            return;
        }
        LocalDate today = time.today();
        each((after, limit) -> store.preparedAttempts(after, limit), AttemptId::value, this::send);
        each((after, limit) -> store.dueCases(today, after, limit), ReceivableId::value, this::collect);
    }

    /** 결과를 모르는 결제를 조회한다. 요청이 막혀 있어도 조회는 한다. */
    public void verifyUnresolved() {
        var sentBefore = time.now().minus(RESPONSE_WAIT);
        each((after, limit) -> store.attemptsToVerify(sentBefore, after, limit), AttemptId::value, this::verify);
    }

    /** 결제일을 기다리지 않는 회수 가운데 받을 돈이 없어진 것을 닫는다. */
    public void closeFinished() {
        each(store::idleCases, ReceivableId::value, transactions::closeIfFinished);
    }

    /**
     * 수단이 바뀌지 않은 채 마지막 재시도일이 지난 미수의 이용을 정지한다(Q46). 결제 요청이 막혀 있으면 하지 않는다.
     * 복원한 뒤라면 이미 받은 결제가 사라져 미수로 보일 수 있고, 풀린 뒤에 실행해도 정지할 것은 그대로 남아 있다.
     */
    public void suspendUnpaidWaitingForMethod() {
        if (gate.isOpen()) {
            each(store::casesNeedingMethod, ReceivableId::value, transactions::suspendIfMethodWaitOver);
        }
    }

    void collect(ReceivableId id) {
        AttemptId attempt = transactions.prepare(id).attempt();
        if (attempt != null) {
            send(attempt);
        }
    }

    void send(AttemptId id) {
        if (transactions.dispatch(id)) {
            request(id);
        }
    }

    /** 보내기로 저장한 결제를 결제사에 보내고 결과를 반영한다. */
    void request(AttemptId id) {
        PaymentAttempt attempt = store.attempt(id);
        String token = store.tokenOf(attempt.paymentMethodId());
        reflect(id, ask(() -> provider.charge(new ChargeRequest(attempt.requestKey(), token, attempt.amount()))));
    }

    void verify(AttemptId id) {
        PaymentAttempt attempt = store.attempt(id);
        Result result = ask(() -> provider.findCharge(attempt.requestKey()));
        reflect(id, result);
        if (result instanceof Result.NotReceived && gate.isOpen()) {
            transactions.prepareResend(id, attempt.dispatchedAt());
            request(id);
        }
    }

    /** 결제사가 결과가 나왔다고 알렸다. 알림의 내용은 믿지 않고 조회한 결과만 반영한다. */
    public Received receive(String requestKey) {
        Optional<PaymentAttempt> attempt = store.findAttempt(provider.code(), requestKey);
        if (attempt.isEmpty()) {
            return Received.NEEDS_REVIEW;
        }
        Result result = ask(() -> provider.findCharge(requestKey));
        if (conclusive(result)) {
            return learn(attempt.get().id(), result) == Learned.CONFLICT ? Received.NEEDS_REVIEW : Received.REFLECTED;
        }
        return result instanceof Result.NotReceived ? Received.NEEDS_REVIEW : Received.STILL_UNKNOWN;
    }

    private void reflect(AttemptId id, Result result) {
        if (conclusive(result)) {
            if (learn(id, result) == Learned.CONFLICT) {
                log.error("이미 확정한 결과와 다른 결제 결과를 받았다: {}", id);
            }
        } else if (store.attempt(id).status() == AttemptStatus.DISPATCHING) {
            try {
                transactions.markUnknown(id);
            } catch (NothingToDo e) {
                log.debug("그 사이 웹훅이나 조회로 결과가 나왔다: {}", id);
            }
        }
    }

    private static boolean conclusive(Result result) {
        return result instanceof Result.Succeeded || result instanceof Result.Declined;
    }

    private Learned learn(AttemptId id, Result result) {
        return transactions.learn(id, new Evidence(result, PaymentTransactions.SYSTEM, UUID.randomUUID().toString(),
                "결제사 조회 " + store.attempt(id).requestKey(), null));
    }

    /** 결제사가 예외를 던져도 처리됐을 수 있으므로 실패가 아니라 모르는 것이다(R04-01). */
    static Result ask(Supplier<Result> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            // 예외의 내용에 결제수단 토큰이 들어 있을 수 있어 종류만 남긴다.
            log.warn("결제사 호출이 실패했다: {}", e.getClass().getName());
            return new Result.Unknown(e.getClass().getSimpleName());
        }
    }

    /** 나눠 읽으며 하나씩 처리한다. 하나가 실패해도 나머지를 계속한다. */
    static <T> void each(BiFunction<UUID, Integer, List<T>> page, Function<T, UUID> key, Consumer<T> work) {
        UUID after = PaymentStore.FIRST;
        List<T> items;
        do {
            items = page.apply(after, PAGE);
            for (T item : items) {
                try {
                    work.accept(item);
                } catch (NothingToDo e) {
                    log.debug("{}: {}", item, e.getMessage());
                } catch (RuntimeException e) {
                    log.warn("처리하지 못했다. 다음 실행에서 다시 한다: {}", item, e);
                }
                after = key.apply(item);
            }
        } while (items.size() == PAGE);
    }
}
