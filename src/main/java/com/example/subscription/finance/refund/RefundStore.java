package com.example.subscription.finance.refund;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 환불 요청의 저장과 조회. 상태를 바꾸는 쪽은 고객 락을 잡은 거래 안에서 다시 읽고 판단한다. */
@Repository
class RefundStore {

    /** 반영하지 못한 강제 반환이 있음을 수납의 변경 이력에 남기는 이름. 이 이력이 있으면 그 수납의 환불을 보내지 않는다. */
    static final String FORCED_RETURN_HELD = "FORCED_RETURN_HELD";

    private static final int PAGE_SIZE = 100;
    /** {@code %s}는 수납의 번호다. */
    private static final String BLOCKED = "EXISTS (SELECT 1 FROM audit_logs a WHERE a.entity_type = 'Receipt'"
            + " AND a.entity_id = %s AND a.action = '" + FORCED_RETURN_HELD + "')";

    private final JdbcClient jdbc;

    RefundStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 승인을 실행하는 거래에서 환불 요청을 저장한다. 승인 하나에 환불은 하나다. */
    void insert(OperationContext context, RefundId id, ReceiptId receiptId, CustomerId customerId, Money amount,
            String provider, String requestKey) {
        jdbc.sql("""
                INSERT INTO refunds (id, receipt_id, customer_id, amount, status, provider, provider_request_key,
                                     approval_id, reason, requested_at)
                SELECT ?, ?, ?, ?, 'REQUESTED', ?, ?, o.approval_id, ?, ? FROM financial_operations o WHERE o.id = ?""")
                .params(id.value(), receiptId.value(), customerId.value(), amount.amount(), provider, requestKey,
                        context.reason(), SqlTime.toSql(context.recordedAt()), context.id().value()).update();
    }

    void dispatching(RefundId id, Instant at) {
        jdbc.sql("UPDATE refunds SET status = 'DISPATCHING', dispatched_at = ? WHERE id = ?")
                .params(SqlTime.toSql(at), id.value()).update();
    }

    void unknown(RefundId id) {
        jdbc.sql("UPDATE refunds SET status = 'UNKNOWN' WHERE id = ?").param(id.value()).update();
    }

    void succeeded(RefundId id, String txnId, Instant at) {
        jdbc.sql("""
                UPDATE refunds SET status = 'SUCCEEDED', provider_txn_id = ?, resolved_at = ?, failure_reason = NULL
                WHERE id = ?""").params(txnId, SqlTime.toSql(at), id.value()).update();
    }

    void failed(RefundId id, String reason, Instant at) {
        jdbc.sql("UPDATE refunds SET status = 'FAILED', failure_reason = ?, resolved_at = ? WHERE id = ?")
                .params(reason, SqlTime.toSql(at), id.value()).update();
    }

    Refund get(RefundId id) {
        return find("WHERE r.id = ?", id.value()).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "환불을 찾을 수 없다"));
    }

    Optional<Refund> findByRequestKey(String provider, String requestKey) {
        return find("WHERE r.provider = ? AND r.provider_request_key = ?", provider, requestKey).stream().findFirst();
    }

    /** 오래된 것부터 돌려준다. */
    List<Refund> findByStatus(RefundStatus status) {
        return find("WHERE r.status = ? ORDER BY r.requested_at, r.id LIMIT ?", status.name(), PAGE_SIZE);
    }

    List<Refund> findByReceipt(ReceiptId id) {
        return find("WHERE r.receipt_id = ? ORDER BY r.requested_at, r.id", id.value());
    }

    /** 결제사에 보낼 환불. 처리하지 못한 것이 앞자리를 막지 않도록 번호를 모두 돌려준다. */
    List<RefundId> toSend(String provider) {
        return ids("status = 'REQUESTED' AND NOT " + BLOCKED.formatted("refunds.receipt_id"), provider);
    }

    /** 보내기로 저장한 뒤 이 시각까지 결과가 저장되지 않은 환불. 보내던 프로세스가 죽었을 수 있다. */
    List<RefundId> sentBefore(String provider, Instant limit) {
        return ids("status = 'DISPATCHING' AND dispatched_at <= ?", provider, SqlTime.toSql(limit));
    }

    List<RefundId> unknown(String provider) {
        return ids("status = 'UNKNOWN'", provider);
    }

    boolean sendBlocked(ReceiptId id) {
        return jdbc.sql("SELECT " + BLOCKED.formatted("?")).param(id.value()).query(Boolean.class).single();
    }

    private List<RefundId> ids(String condition, String provider, Object... params) {
        var all = new ArrayList<Object>(List.of(provider));
        all.addAll(List.of(params));
        return jdbc.sql("SELECT id FROM refunds WHERE provider = ? AND " + condition + " ORDER BY requested_at, id")
                .params(all).query(UUID.class).list().stream().map(RefundId::new).toList();
    }

    private List<Refund> find(String condition, Object... params) {
        return jdbc.sql("SELECT r.*, " + BLOCKED.formatted("r.receipt_id") + " AS send_blocked FROM refunds r " + condition)
                .params(params).query((row, number) -> map(row)).list();
    }

    private static Refund map(ResultSet row) throws SQLException {
        return new Refund(new RefundId(row.getObject("id", UUID.class)), new ReceiptId(row.getObject("receipt_id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), Money.won(row.getLong("amount")),
                RefundStatus.valueOf(row.getString("status")), row.getString("provider"),
                row.getString("provider_request_key"), row.getString("provider_txn_id"),
                new ApprovalId(row.getObject("approval_id", UUID.class)), row.getString("reason"),
                SqlTime.get(row, "requested_at"), SqlTime.get(row, "dispatched_at"), SqlTime.get(row, "resolved_at"),
                row.getString("failure_reason"), row.getBoolean("send_blocked"));
    }
}
