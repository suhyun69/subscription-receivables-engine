package com.example.subscription.reporting.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.subscription.application.port.SubscriptionStatus;

/**
 * 고객 한 명의 청구 요약(R06-02). 구독, 청구, 채권, 결제, 수납, 충당의 상태는 하나로 합치지 않는다(R06-01). 금액은 원이다.
 *
 * @param paymentMethod 등록한 결제수단의 가린 표시. 없으면 {@code null}
 */
public record BillingSummary(UUID customerId, LocalDate asOfDate, Totals totals, String paymentMethod,
        List<Subscription> subscriptions, List<Receipt> receipts) {

    /**
     * 확정한 회차와 수납의 합. 청구 예정액은 채권이 아니라서 넣지 않는다.
     *
     * @param writtenOff  고객 화면에는 {@code null}
     * @param overdue     미수잔액 중 납부기한이 지난 금액
     * @param unallocated 미충당 수납금. 미수잔액에서 빼지 않은 금액이다
     */
    public record Totals(long confirmed, long collected, Long writtenOff, long outstanding, long overdue, long unallocated) {
    }

    /** @param cycles 확정한 회차가 번호 순서로 있고, 이용 중이면 다음 회차의 예정이 마지막에 있다 */
    public record Subscription(UUID subscriptionId, SubscriptionStatus status, String planName, long price, LocalDate joinedOn,
            List<Cycle> cycles) {
    }

    /** 청구의 상태(PRD §7). */
    public enum BillingStatus { PLANNED, FINALIZED, VOIDED }

    /**
     * 회차.
     *
     * @param cycleId       아직 저장하지 않은 예정이면 {@code null}
     * @param pendingChange 적용하지 않은 예약 변경이 있어 예정이 달라질 수 있는가. 확정했으면 거짓이다
     * @param dueDate       추가 청구로 늦춰졌으면 늦춘 날이다(Q33)
     * @param expected      청구 예정액. 확정했으면 {@code null}
     * @param receivable    예정이면 {@code null}
     */
    public record Cycle(UUID cycleId, int cycleNumber, BillingStatus billingStatus, boolean pendingChange,
            LocalDate serviceStart, LocalDate serviceEnd, LocalDate billingDate, LocalDate dueDate, Long expected,
            Receivable receivable, Payment payment) {
    }

    /**
     * 채권의 상태와 금액.
     *
     * @param state       {@link CollectionState}의 이름. 고객 화면에서 상각으로 끝난 채권은 {@link #CLOSED}다
     * @param confirmed   확정액. 추가 청구와 차감을 반영했다
     * @param collected   회수액. 유효 충당액이다
     * @param outstanding 미수잔액
     */
    public record Receivable(UUID receivableId, String state, boolean overdue, long confirmed, long collected,
            Long writtenOff, long outstanding) {

        static final String CLOSED = "CLOSED";

        private Receivable forCustomer() {
            String shown = state.equals(CollectionState.CLOSED_WRITTEN_OFF.name()) ? CLOSED : state;
            return new Receivable(receivableId, shown, overdue, confirmed, collected, null, outstanding);
        }
    }

    /**
     * 자동결제.
     *
     * @param collectionStatus 자동 회수의 상태. 예정인 회차나 0원 회차면 {@code null}
     * @param nextAttemptOn    다음 자동결제 예정일. 결제할 금액이나 예정이 없으면 {@code null}
     * @param lastAttempt      보낸 적이 없으면 {@code null}
     */
    public record Payment(String collectionStatus, LocalDate nextAttemptOn, Attempt lastAttempt) {
    }

    public record Attempt(int attemptNo, long amount, String status, FailureClass failureClass, Instant resolvedAt) {
    }

    public enum ReceiptStatus { CONFIRMED, PARTIALLY_RETURNED, RETURNED }

    /** 수납금이 얼마나 충당됐는가. {@code REVERSED}는 충당을 모두 취소한 것이다. */
    public enum AllocationState { UNALLOCATED, PARTIALLY_ALLOCATED, FULLY_ALLOCATED, REVERSED }

    /** @param reservedForRefund 미충당 수납금 중 환불 결과를 기다리는 금액 */
    public record Receipt(UUID receiptId, NewReceipt.Method method, Instant receivedAt, ReceiptStatus status,
            AllocationState allocationState, long gross, long returned, long allocated, long unallocated,
            long reservedForRefund, List<Allocation> allocations) {
    }

    public enum AllocationStatus { ACTIVE, PARTIALLY_REVERSED, REVERSED }

    /** @param effective 취소하고 남은 금액 */
    public record Allocation(UUID allocationId, UUID receivableId, AllocationStatus status, long amount, long effective) {
    }

    /** 상각은 내부 처리라 고객에게 알리지 않는다(Q40). 완납으로 보이지도 않게 한다. */
    BillingSummary forCustomer() {
        var visible = new Totals(totals.confirmed, totals.collected, null, totals.outstanding, totals.overdue, totals.unallocated);
        return new BillingSummary(customerId, asOfDate, visible, paymentMethod, subscriptions.stream()
                .map(s -> new Subscription(s.subscriptionId, s.status, s.planName, s.price, s.joinedOn, s.cycles.stream()
                        .map(c -> new Cycle(c.cycleId, c.cycleNumber, c.billingStatus, c.pendingChange, c.serviceStart,
                                c.serviceEnd, c.billingDate, c.dueDate, c.expected,
                                c.receivable == null ? null : c.receivable.forCustomer(), c.payment)).toList())).toList(),
                receipts);
    }
}
