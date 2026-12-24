package com.example.subscription.finance.refund;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 내부 금액과 맞지 않아 반영하지 못한 차지백과 강제 취소. 처리하지 않은 것이 있으면 그 수납의 환불을 막는다(Q49). */
@Repository
class HeldReturns {

    enum Resolution {
        /** 쓸 수 있는 금액과 충당액 안에서 반영한다. */
        REFLECT,
        /** 금액은 바꾸지 않고 환불 차단만 푼다. */
        RELEASE
    }

    /**
     * @param txnId      반환의 외부 거래 번호
     * @param resolution 아직 처리하지 않았으면 {@code null}
     */
    record HeldReturn(UUID id, ReceiptId receiptId, ReturnKind kind, Money amount, String source, String txnId,
            Instant occurredAt, Resolution resolution) {
    }

    private final JdbcClient jdbc;

    HeldReturns(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void hold(OperationContext context, ReceiptId receiptId, ReturnKind kind, Money amount, String source, String txnId,
            Instant occurredAt) {
        jdbc.sql("""
                INSERT INTO held_returns (id, receipt_id, kind, amount, source, external_txn_id, occurred_at, operation_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), receiptId.value(), kind.name(), amount.amount(), source, txnId,
                        SqlTime.toSql(occurredAt), context.id().value())
                .update();
    }

    /** 고객 락을 잡은 거래 안에서만 바뀌므로 그 안에서 읽은 값은 저장할 때까지 그대로다. */
    HeldReturn get(ReceiptId receiptId, String txnId) {
        return jdbc.sql("SELECT * FROM held_returns WHERE receipt_id = ? AND external_txn_id = ?")
                .params(receiptId.value(), txnId).query(HeldReturns::read).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "반영하지 못한 차지백이나 강제 취소를 찾을 수 없다"));
    }

    void resolve(OperationContext context, HeldReturn held, Resolution resolution) {
        jdbc.sql("UPDATE held_returns SET resolution = ?, resolution_operation_id = ? WHERE id = ?")
                .params(resolution.name(), context.id().value(), held.id()).update();
    }

    private static HeldReturn read(ResultSet row, int number) throws SQLException {
        String resolution = row.getString("resolution");
        return new HeldReturn(row.getObject("id", UUID.class), new ReceiptId(row.getObject("receipt_id", UUID.class)),
                ReturnKind.valueOf(row.getString("kind")), Money.won(row.getLong("amount")), row.getString("source"),
                row.getString("external_txn_id"), SqlTime.get(row, "occurred_at"),
                resolution == null ? null : Resolution.valueOf(resolution));
    }
}
