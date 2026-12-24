package com.example.subscription.reporting.application;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.receivables.application.port.CollectionState;

/** 채권 목록과 합계(R10-01, R10-02). 금액은 원이다. */
public final class ReceivableReport {

    private ReceivableReport() {
    }

    /**
     * @param totals     이 쪽이 아니라 조건에 맞는 채권 전체의 합
     * @param nextCursor 다음 쪽이 없으면 {@code null}. 과거를 조회할 때는 {@code basis}의 두 값을 함께 보내야 같은 시점이 이어진다
     */
    public record Page(ReportBasis basis, List<Row> items, Totals totals, String nextCursor) {
    }

    /**
     * 채권 하나.
     *
     * @param dueDate     기준 시점의 납부기한
     * @param original    최초 발생액
     * @param adjusted    추가 청구에서 차감과 취소를 뺀 금액
     * @param principal   순확정액. {@code original + adjusted}
     * @param collected   회수액. 유효 충당액이고 상각은 들어 있지 않다
     * @param outstanding 미수잔액. {@code principal - collected - writtenOff}
     * @param disputed    과거를 조회했으면 {@code null}
     */
    public record Row(UUID receivableId, UUID customerId, UUID subscriptionId, UUID cycleId, int cycleNumber,
            LocalDate serviceStart, LocalDate serviceEnd, LocalDate dueDate, CollectionState state, boolean overdue,
            Boolean disputed, long original, long adjusted, long principal, long collected, long writtenOff,
            long outstanding) {
    }

    /** @param overdue 미수잔액 중 납부기한이 지난 금액 */
    public record Totals(long count, long original, long adjusted, long principal, long collected, long writtenOff,
            long outstanding, long overdue) {
    }

    /**
     * 수납금의 합. 채권의 회수액이나 미수잔액에 섞지 않는다.
     *
     * @param allocated         채권에 유효하게 충당된 금액
     * @param unallocated       미충당 수납금. {@code received - returned - allocated}
     * @param reservedForRefund 미충당 수납금 중 환불 결과를 기다리는 금액
     * @param unidentified      미충당 수납금 중 고객을 모르는 금액
     */
    public record ReceiptTotals(long received, long returned, long allocated, long unallocated, long reservedForRefund,
            long unidentified) {
    }

    /** @param customerId 전체 고객이면 {@code null} */
    public record Summary(ReportBasis basis, UUID customerId, Totals receivables, ReceiptTotals receipts) {
    }
}
