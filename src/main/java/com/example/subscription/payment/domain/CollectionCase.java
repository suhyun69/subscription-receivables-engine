package com.example.subscription.payment.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaConstant;
import com.example.subscription.common.tla.TlaVariable;

/**
 * 채권 하나의 자동 회수(R04). 바꾸는 메서드는 새 값을 돌려준다.
 *
 * @param initialCollectionDate 재시도 간격을 세는 기준일. 끝난 회수를 다시 시작하면 바뀐다(Q34)
 * @param nextAttemptOn         다음 자동결제일. 결제를 보내고 결과를 기다리는 동안에는 그 결제의 예정일이 남아 있다.
 *                              비어 있으면 자동결제 일정이 없다
 * @param attemptsSent          보낸 자동결제의 수. 고객이 직접 낸 것은 세지 않는다(Q47). 다시 시작하거나 수단을 바꿔도 줄지 않는다(R04-02)
 * @param maxAttempts           첫 결제와 재시도를 합친 한도
 * @param methodWaitEndedOn     수단 변경을 기다리다 지나 이용정지를 이미 판단한 마지막 재시도일(Q46). 없으면 {@code null}
 */
public record CollectionCase(ReceivableId receivableId, CustomerId customerId, PolicyVersionId dunningPolicyId,
        LocalDate initialCollectionDate, LocalDate nextAttemptOn, @TlaVariable("R04.used") int attemptsSent,
        @TlaConstant("R04.MaxRetry") int maxAttempts, @TlaVariable("R04.stopped") CollectionStatus status, String stopReason,
        LocalDate methodWaitEndedOn) {

    public static CollectionCase scheduled(ReceivableId receivableId, CustomerId customerId, PolicyVersionId dunningPolicyId,
            LocalDate collectionDate, int maxRetries) {
        return new CollectionCase(receivableId, customerId, dunningPolicyId, collectionDate, collectionDate, 0,
                1 + maxRetries, CollectionStatus.SCHEDULED, null, null);
    }

    public int remainingAttempts() {
        return maxAttempts - attemptsSent;
    }

    /** 자동결제일을 기다리는가. */
    public boolean waiting() {
        return status == CollectionStatus.SCHEDULED || status == CollectionStatus.WAITING_RETRY;
    }

    /** 보낸 결제의 결과를 기다리는가. */
    public boolean awaitingResult() {
        return status == CollectionStatus.IN_FLIGHT || status == CollectionStatus.VERIFYING;
    }

    /** 자동결제 일정이 살아 있는가. 수단이 바뀌기를 기다리는 동안도 살아 있다. */
    public boolean automatic() {
        return nextAttemptOn != null || status == CollectionStatus.NEEDS_METHOD;
    }

    /**
     * {@code after}보다 뒤인 첫 결제일(Q06). 이미 지난 날일 수 있고, 그러면 바로 결제할 때가 된 것이다.
     * 여러 번 밀렸어도 마지막으로 보낸 날의 뒤부터 세므로 한 번만 하게 된다(Q11).
     *
     * @param after 마지막으로 보낸 날. 보낸 적이 없으면 {@code null}
     * @return 남은 횟수나 날짜가 없으면 비어 있다
     */
    public Optional<LocalDate> nextSlot(List<Integer> retryAfterDays, LocalDate after) {
        return slots(retryAfterDays, after).findFirst();
    }

    /** 결제수단이 바뀐 뒤의 첫 결제일. 멈춰 있던 동안 지난 날은 건너뛰고 다음 예정일을 기다린다(Q06). */
    public Optional<LocalDate> upcomingSlot(List<Integer> retryAfterDays, LocalDate after, LocalDate today) {
        return slots(retryAfterDays, after).filter(slot -> !slot.isBefore(today)).findFirst();
    }

    private Stream<LocalDate> slots(List<Integer> retryAfterDays, LocalDate after) {
        if (remainingAttempts() <= 0) {
            return Stream.empty();
        }
        return Stream.concat(Stream.of(0), retryAfterDays.stream()).map(initialCollectionDate::plusDays)
                .filter(slot -> after == null || slot.isAfter(after));
    }

    /** 이 기준일로 세는 마지막 재시도일(Q06). */
    public LocalDate lastRetryDay(List<Integer> retryAfterDays) {
        return initialCollectionDate.plusDays(retryAfterDays.stream().mapToInt(Integer::intValue).max().orElse(0));
    }

    /** 수단이 바뀌지 않은 채 마지막 재시도일이 지났는데 아직 이용정지를 판단하지 않았는가(Q46). */
    public boolean methodWaitOver(List<Integer> retryAfterDays, LocalDate today) {
        LocalDate last = lastRetryDay(retryAfterDays);
        return status == CollectionStatus.NEEDS_METHOD && today.isAfter(last) && !last.equals(methodWaitEndedOn);
    }

    /** 이용정지를 판단했다. 며칠 뒤에 다시 확인해도, 담당자가 정지를 푼 뒤에도 같은 일로 다시 정지하지 않는다. */
    public CollectionCase methodWaitEnded(List<Integer> retryAfterDays) {
        return new CollectionCase(receivableId, customerId, dunningPolicyId, initialCollectionDate, nextAttemptOn, attemptsSent,
                maxAttempts, status, stopReason, lastRetryDay(retryAfterDays));
    }

    public CollectionCase sent() {
        return with(initialCollectionDate, nextAttemptOn, attemptsSent + 1, CollectionStatus.IN_FLIGHT);
    }

    /** 보낸 줄 몰랐던 결제가 확인됐다. 백업에서 복원했을 때만 생긴다. */
    public CollectionCase countedLate() {
        return with(initialCollectionDate, nextAttemptOn, Math.min(attemptsSent + 1, maxAttempts), status);
    }

    public CollectionCase verifying() {
        return with(initialCollectionDate, nextAttemptOn, attemptsSent, CollectionStatus.VERIFYING);
    }

    public CollectionCase needsMethod() {
        return with(initialCollectionDate, null, attemptsSent, CollectionStatus.NEEDS_METHOD);
    }

    public CollectionCase exhausted() {
        return with(initialCollectionDate, null, attemptsSent, CollectionStatus.EXHAUSTED);
    }

    public CollectionCase closed() {
        return with(initialCollectionDate, null, attemptsSent, CollectionStatus.CLOSED);
    }

    public CollectionCase stopped(String reason) {
        return new CollectionCase(receivableId, customerId, dunningPolicyId, initialCollectionDate, null, attemptsSent,
                maxAttempts, CollectionStatus.STOPPED, reason, methodWaitEndedOn);
    }

    /**
     * 첫 결제일과 간격의 기준일을 바꾼다. 횟수는 그대로다(Q34). 결과를 기다리는 결제가 있거나 수단이 필요하면
     * 상태를 그대로 두고, 그 일이 끝난 뒤 새 기준일로 이어 간다.
     */
    public CollectionCase startingOn(LocalDate date) {
        if (remainingAttempts() <= 0) {
            return awaitingResult() ? with(date, null, attemptsSent, status) : exhausted();
        }
        if (status == CollectionStatus.NEEDS_METHOD) {
            return with(date, null, attemptsSent, status);
        }
        return with(date, date, attemptsSent, awaitingResult() ? status : CollectionStatus.SCHEDULED);
    }

    /** 아직 보내지 않은 첫 결제의 날짜를 옮긴다(R02-03). */
    public CollectionCase movedTo(LocalDate date) {
        return with(date, date, attemptsSent, CollectionStatus.SCHEDULED);
    }

    /** 자동결제일을 기다린다. 한 번도 보내지 않았으면 재시도가 아니다. */
    public CollectionCase waitingFor(LocalDate date) {
        return with(initialCollectionDate, date, attemptsSent,
                attemptsSent == 0 ? CollectionStatus.SCHEDULED : CollectionStatus.WAITING_RETRY);
    }

    private CollectionCase with(LocalDate initial, LocalDate next, int sent, CollectionStatus changed) {
        return new CollectionCase(receivableId, customerId, dunningPolicyId, initial, next, sent, maxAttempts, changed, stopReason,
                methodWaitEndedOn);
    }
}
