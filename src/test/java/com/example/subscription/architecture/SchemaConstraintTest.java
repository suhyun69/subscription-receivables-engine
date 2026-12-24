package com.example.subscription.architecture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import com.example.subscription.testing.TestPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;

/** 규칙을 어기는 SQL을 DB가 거부하는지 애플리케이션 계정으로 확인한다. */
class SchemaConstraintTest {

    private static final String CUSTOMER = id(1);
    private static final String OPERATION = id(2);
    private static final String SUBSCRIPTION = id(3);
    private static final String CYCLE = id(4);
    private static final String TERM = id(5);
    private static final String RECEIVABLE = id(6);
    private static final String INVOICE = id(7);
    private static final String RECEIPT = id(8);
    private static final String ALLOCATION = id(9);
    private static final String SNAPSHOT = id(10);
    private static final String PLAN_VERSION = id(11);
    private static final String POLICY = id(12);
    private static final String METHOD = id(13);
    private static final String ORIGIN = id(14);
    private static final String APPROVAL = id(15);

    private Connection db;

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(TestPostgres.url(), TestPostgres.ownerUser(), TestPostgres.ownerPassword())
                .placeholders(Map.of("app_role", TestPostgres.APP_USER))
                .load().migrate();
    }

    /** 확정된 10,000원 회차 하나와 6,000원을 충당한 수납 10,000원을 만든다. */
    @BeforeEach
    void seed() throws SQLException {
        TestPostgres.reset();
        db = TestPostgres.connectAsApp();
        db.setAutoCommit(false);
        run("INSERT INTO financial_operations VALUES ('%s','k1','T','%s','a',NULL,NULL,'2026-03-02','2026-03-02',now())",
                OPERATION, CUSTOMER);
        run("INSERT INTO plans VALUES ('%s','P','기본','조건','ON_SALE',now())", id(20));
        run("INSERT INTO plan_versions VALUES ('%s','%s',1,10000,'MONTHLY','NEW_SUBSCRIBERS','2026-01-01','PUBLISHED',now(),'a',now())",
                PLAN_VERSION, id(20));
        run("INSERT INTO policy_versions VALUES ('%s','DUNNING','D',1,'{}','2026-01-01','PUBLISHED',now(),'a',now())", POLICY);
        run("INSERT INTO subscriptions VALUES ('%s','%s','ACTIVE',NULL,'2026-03-02',2,2,'2026-04-02',now(),0)",
                SUBSCRIPTION, CUSTOMER);
        run("INSERT INTO subscription_terms VALUES ('%s','%s',1,'%s','%s',NULL,'%s','2026-03-02',NULL,'%s',now())",
                TERM, SUBSCRIPTION, PLAN_VERSION, POLICY, POLICY, OPERATION);
        cycle(CYCLE, 1, "2026-03-02", "2026-04-02");
        run("INSERT INTO pricing_snapshots VALUES ('%s','{}','{}','1',now())", SNAPSHOT);
        invoice(INVOICE, "ORIGINAL", 10000, INVOICE, null, null);
        run("INSERT INTO receivables (id,cycle_id,subscription_id,customer_id,due_date,zero_charge,principal,balance,opened_at)"
                + " VALUES ('%s','%s','%s','%s','2026-03-09',false,10000,10000,now())",
                RECEIVABLE, CYCLE, SUBSCRIPTION, CUSTOMER);
        movement(ORIGIN, 1, "ORIGIN", 10000, 10000, "'" + INVOICE + "'", "NULL", "NULL", "2026-03-02");
        receipt(RECEIPT, "'" + CUSTOMER + "'", "txn-1");
        allocation(ALLOCATION, 6000, "NULL");
        run("INSERT INTO payment_methods VALUES ('%s','%s','fake','tok','****','ACTIVE',now())", METHOD, CUSTOMER);
        run("INSERT INTO collection_cases (receivable_id,customer_id,dunning_policy_id,initial_collection_date,max_attempts,status,created_at)"
                + " VALUES ('%s','%s','%s','2026-03-02',4,'SCHEDULED',now())", RECEIVABLE, CUSTOMER, POLICY);
        run("INSERT INTO approval_requests (id,type,customer_id,target_id,proposal,observed_state,reason,status,requested_by,requested_at)"
                + " VALUES ('%s','WRITE_OFF','%s','%s','{}','s','r','PENDING','kim',now())", APPROVAL, CUSTOMER, RECEIVABLE);
        db.commit();
    }

    @AfterEach
    void close() throws SQLException {
        db.rollback();
        db.close();
    }

    @Test
    void 같은_구독의_같은_회차_번호는_하나다() {
        rejects("uq_cycle", () -> cycle(id(30), 1, "2026-04-02", "2026-05-02"));
    }

    @Test
    void 같은_구독의_이용기간은_겹치지_않는다() {
        rejects("ex_cycle_overlap", () -> cycle(id(30), 2, "2026-04-01", "2026-05-01"));
    }

    @Test
    void 이용기간의_끝은_시작보다_뒤다() {
        rejects("ck_cycle_range", () -> cycle(id(30), 2, "2026-05-02", "2026-05-02"));
    }

    @Test
    void 확정한_회차는_결제_예정일만_바꿀_수_있다() throws SQLException {
        run("UPDATE billing_cycles SET collection_date = '2026-03-05' WHERE id = '%s'", CYCLE);
        rejectsState("23001", () -> run("UPDATE billing_cycles SET due_date = '2026-03-20' WHERE id = '%s'", CYCLE));
    }

    @Test
    void 회차의_원본_청구는_하나다() {
        rejects("uq_original_invoice", () -> invoice(id(30), "ORIGINAL", 5000, id(30), null, null));
    }

    @Test
    void 산정_항목의_합이_청구_금액과_다르면_저장되지_않는다() throws SQLException {
        cycle(id(31), 2, "2026-04-02", "2026-05-02");
        run("INSERT INTO invoices VALUES ('%s','%s','D-x','ORIGINAL',9000,'2026-03-09','%s',NULL,NULL,'%s',NULL,'%s','2026-03-02',now())",
                id(30), id(31), id(30), SNAPSHOT, OPERATION);
        run("INSERT INTO invoice_lines VALUES ('%s',1,'PLAN_FEE',10000,NULL,NULL,'이용료')", id(30));
        rejects("ck_invoice_total", () -> db.commit());
    }

    @Test
    void 대체_청구는_취소된_청구만_한_번_대신한다() throws SQLException {
        rejects("fk_replaces_voided", () -> invoice(id(30), "REPLACEMENT", 8000, INVOICE, null, INVOICE));
        invoice(id(31), "VOID_NOTE", -10000, INVOICE, INVOICE, null);
        invoice(id(32), "REPLACEMENT", 8000, INVOICE, null, INVOICE);
        rejects("uq_replaced_once", () -> invoice(id(33), "REPLACEMENT", 8000, INVOICE, null, INVOICE));
        rejects("uq_voided_once", () -> invoice(id(34), "VOID_NOTE", -10000, INVOICE, INVOICE, null));
    }

    @Test
    void 채권은_회차마다_하나다() {
        rejects("uq_receivable_cycle", () -> run(
                "INSERT INTO receivables (id,cycle_id,subscription_id,customer_id,due_date,zero_charge,opened_at)"
                        + " VALUES ('%s','%s','%s','%s','2026-03-09',false,now())", id(30), CYCLE, SUBSCRIPTION, CUSTOMER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"balance = 9999", "allocated = 10001, balance = -1", "written_off = -1, balance = 10001"})
    void 채권_잔액의_등식이_깨지지_않는다(String change) {
        rejects("ck_ar_balance", () -> run("UPDATE receivables SET " + change + " WHERE id = '%s'", RECEIVABLE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allocated = 10001", "returned = 5000, allocated = 5001", "reserved = 4001, allocated = 6000", "returned = -1"})
    void 수납의_충당과_반환은_받은_금액을_넘지_않는다(String change) {
        rejects("ck_receipt_balance", () -> run("UPDATE receipts SET " + change + " WHERE id = '%s'", RECEIPT));
    }

    @Test
    void 고객을_모르는_수납은_충당할_수_없다() throws SQLException {
        receipt(id(30), "NULL", "txn-2");
        rejects("ck_receipt_customer", () -> run("UPDATE receipts SET allocated = 1 WHERE id = '%s'", id(30)));
    }

    @Test
    void 수납의_고객은_한_번만_정한다() throws SQLException {
        receipt(id(30), "NULL", "txn-2");
        run("UPDATE receipts SET customer_id = '%s' WHERE id = '%s'", CUSTOMER, id(30));
        rejectsState("23001", () -> run("UPDATE receipts SET customer_id = '%s' WHERE id = '%s'", id(99), id(30)));
    }

    @Test
    void 다른_고객의_수납으로는_충당할_수_없다() throws SQLException {
        receipt(id(30), "'" + id(99) + "'", "txn-2");
        for (String customer : new String[] {CUSTOMER, id(99)}) {
            rejectsState("23503", () -> run(
                    "INSERT INTO allocations VALUES ('%s','%s','%s','%s',100,NULL,'r','a','%s','2026-03-02',now())",
                    id(31), id(30), RECEIVABLE, customer, OPERATION));
        }
    }

    @Test
    void 충당_취소의_누계는_원래_충당액을_넘지_않는다() throws SQLException {
        allocation(id(30), -4000, "'" + ALLOCATION + "'");
        rejects("ck_allocation_reversal", () -> allocation(id(31), -2001, "'" + ALLOCATION + "'"));
        allocation(id(32), -2000, "'" + ALLOCATION + "'");
        rejects("ck_allocation_reversal", () -> allocation(id(33), -1, "'" + id(30) + "'"));
    }

    @Test
    void 같은_외부_거래는_한_번만_수납한다() {
        rejects("uq_receipt_txn", () -> receipt(id(30), "NULL", "txn-1"));
    }

    @Test
    void 같은_거래_번호와_같은_요청_번호는_한_번만_저장한다() throws SQLException {
        rejects("financial_operations_operation_key_key", () -> run(
                "INSERT INTO financial_operations VALUES ('%s','k1','T',NULL,'a',NULL,NULL,'2026-03-02','2026-03-02',now())", id(30)));
        run("INSERT INTO idempotency_records VALUES ('s','k','h','%s',NULL,now())", OPERATION);
        rejects("idempotency_records_pkey",
                () -> run("INSERT INTO idempotency_records VALUES ('s','k','h2','%s',NULL,now())", OPERATION));
    }

    @Test
    void 같은_외부_메시지는_한_번만_받는다() throws SQLException {
        String sql = "INSERT INTO inbox_events (source,event_id,payload,payload_hash,received_at) VALUES ('pg','e1','{}','h',now())";
        run(sql);
        rejects("uq_inbox", () -> run(sql));
    }

    @ParameterizedTest
    @CsvSource({"PREPARED,NULL", "DISPATCHING,now()", "UNKNOWN,now()"})
    void 결과를_모르는_시도가_있으면_새_시도를_만들_수_없다(String status, String dispatchedAt) throws SQLException {
        attempt(id(30), 1, status, dispatchedAt);
        rejects("uq_unresolved_attempt", () -> attempt(id(31), 2, "PREPARED", "NULL"));
    }

    @Test
    void 증거_없이_결제를_성공으로_바꿀_수_없다() throws SQLException {
        attempt(id(30), 1, "DISPATCHING", "now()");
        rejects("ck_attempt_evidence", () -> run(
                "UPDATE payment_attempts SET status = 'SUCCEEDED', resolved_at = now() WHERE id = '%s'", id(30)));
        rejects("ck_attempt_evidence", () -> run(
                "UPDATE payment_attempts SET status = 'FAILED', resolved_at = now() WHERE id = '%s'", id(30)));
    }

    @Test
    void 재시도는_정한_횟수를_넘지_않는다() {
        rejects("ck_retry_limit", () -> run(
                "UPDATE collection_cases SET attempts_sent = 5 WHERE receivable_id = '%s'", RECEIVABLE));
    }

    @Test
    void 끝난_회수를_다시_시작해도_보낸_횟수는_한도를_넘지_않는다() throws SQLException {
        run("UPDATE collection_cases SET status = 'CLOSED', attempts_sent = 3 WHERE receivable_id = '%s'", RECEIVABLE);
        run("UPDATE collection_cases SET status = 'SCHEDULED', initial_collection_date = '2026-03-20',"
                + " next_attempt_on = '2026-03-20' WHERE receivable_id = '%s'", RECEIVABLE);
        run("UPDATE collection_cases SET attempts_sent = attempts_sent + 1 WHERE receivable_id = '%s'", RECEIVABLE);
        rejects("ck_retry_limit", () -> run(
                "UPDATE collection_cases SET attempts_sent = attempts_sent + 1 WHERE receivable_id = '%s'", RECEIVABLE));
    }

    @Test
    void 원장의_순번과_발생_기록은_하나씩이다() throws SQLException {
        rejects("uq_ar_seq", () -> movement(id(30), 1, "WRITE_OFF", -1, 9999, "NULL", "NULL", "NULL", "2026-03-02"));
        rejects("uq_ar_line", () -> movement(id(30), 2, "ORIGIN", 1, 10001, "'" + INVOICE + "'", "NULL", "NULL", "2026-03-02"));
        // 다른 거래로 다시 기록해도 발생은 하나다.
        run("INSERT INTO financial_operations VALUES ('%s','k2','T',NULL,'a',NULL,NULL,'2026-03-02','2026-03-02',now())", id(31));
        rejects("uq_ar_origin", () -> run(
                "INSERT INTO receivable_movements VALUES ('%s','%s',2,'%s','ORIGIN',1,10001,'%s',NULL,NULL,NULL,'2026-03-02','2026-03-02',now())",
                id(30), RECEIVABLE, id(31), INVOICE));
    }

    @Test
    void 변동의_종류와_부호와_근거가_맞아야_한다() {
        rejects("ck_ar_kind", () -> movement(id(30), 2, "WRITE_OFF", 1, 10001, "NULL", "NULL", "NULL", "2026-03-02"));
        rejects("ck_ar_source", () -> movement(id(30), 2, "REVERSE_WRITE_OFF", 1, 10001, "NULL", "NULL", "NULL", "2026-03-02"));
        rejects("ck_ar_source", () -> movement(id(30), 2, "ALLOCATE", -1, 9999, "NULL", "NULL", "NULL", "2026-03-02"));
    }

    @Test
    void 마감된_날짜에는_기록할_수_없다() throws SQLException {
        run("UPDATE posting_gate SET closed_through = '2026-03-31'");
        rejects("ck_posting_open", () -> movement(id(30), 2, "WRITE_OFF", -1, 9999, "NULL", "NULL", "NULL", "2026-03-31"));
        movement(id(30), 2, "WRITE_OFF", -1, 9999, "NULL", "NULL", "NULL", "2026-04-01");
    }

    @Test
    void 요청자는_자기_요청을_승인할_수_없다() throws SQLException {
        rejectsState("23514", () -> run(
                "UPDATE approval_requests SET status = 'APPROVED', decided_by = 'kim', decided_at = now() WHERE id = '%s'", APPROVAL));
        run("UPDATE approval_requests SET status = 'APPROVED', decided_by = 'lee', decided_at = now() WHERE id = '%s'", APPROVAL);
    }

    @Test
    void 발행한_요금제는_고칠_수_없다() {
        rejectsState("23001", () -> run("UPDATE plan_versions SET price = 1 WHERE id = '%s'", PLAN_VERSION));
    }

    @Test
    void 해지된_구독은_되살릴_수_없다() throws SQLException {
        run("UPDATE subscriptions SET status = 'CANCELLED' WHERE id = '%s'", SUBSCRIPTION);
        rejectsState("23001", () -> run("UPDATE subscriptions SET status = 'ACTIVE' WHERE id = '%s'", SUBSCRIPTION));
    }

    @Test
    void 취소된_수납만_같은_거래로_한_번_다시_등록한다() throws SQLException {
        rejects("ck_receipt_replaces", () -> receiptAgain(id(30), RECEIPT, "txn-1"));
        returned(id(31), "CANCELLATION", "RECEIPT_REVERSAL", RECEIPT);
        rejects("ck_receipt_replaces", () -> receiptAgain(id(30), RECEIPT, "txn-2"));
        rejects("uq_receipt_txn", () -> receipt(id(30), "NULL", "txn-1"));
        receiptAgain(id(30), RECEIPT, "txn-1");
        rejects("uq_receipt_replaces", () -> receiptAgain(id(32), RECEIPT, "txn-1"));
    }

    @Test
    void 수납_취소의_기록은_그_수납을_가리킨다() {
        rejects("ck_receipt_reversal", () -> returned(id(31), "CANCELLATION", "RECEIPT_REVERSAL", "다른 번호"));
        rejects("ck_receipt_reversal", () -> returned(id(31), "CHARGEBACK", "RECEIPT_REVERSAL", RECEIPT));
    }

    @Test
    void 반영하지_못한_차지백은_거래마다_하나이고_처리만_기록할_수_있다() throws SQLException {
        heldReturn(id(31), "cb-1");
        rejects("uq_held_return_txn", () -> heldReturn(id(32), "cb-1"));
        // 처리와 그 거래는 함께 남는다.
        rejectsState("23514", () -> run("UPDATE held_returns SET resolution = 'RELEASE'"));
        rejectsState("42501", () -> run("UPDATE held_returns SET amount = 1"));
        run("UPDATE held_returns SET resolution = 'RELEASE', resolution_operation_id = '%s'", OPERATION);
    }

    @Test
    void 송금한_환불은_결제사에_보내지_않고_증빙이_있어야_확정된다() throws SQLException {
        refund(id(31), "MANUAL_TRANSFER");
        rejects("ck_refund_manual", () -> run("UPDATE refunds SET status = 'DISPATCHING', dispatched_at = now()"));
        rejects("ck_refund_manual", () -> run(
                "UPDATE refunds SET status = 'SUCCEEDED', provider_txn_id = 't', resolved_at = now()"));
        run("UPDATE refunds SET status = 'SUCCEEDED', provider_txn_id = 't', proof_ref = 'p', resolved_at = now()");
    }

    @Test
    void 결제수단이_없는_시도는_다시_등록한_성공뿐이다() throws SQLException {
        String insert = "INSERT INTO payment_attempts (id,receivable_id,customer_id,attempt_no,amount,provider,provider_request_key,"
                + "kind,prepared_at,status,dispatched_at,provider_txn_id,receipt_id,resolved_at)"
                + " VALUES ('" + id(31) + "','" + RECEIVABLE + "','" + CUSTOMER + "',1,1000,'fake','k',";
        rejects("ck_recovered_attempt", () -> run(insert + "'AUTOMATIC',now(),'SUCCEEDED',now(),'t','" + RECEIPT + "',now())"));
        rejects("ck_recovered_attempt", () -> run(insert + "'RECOVERED',now(),'PREPARED',NULL,NULL,NULL,NULL)"));
        run(insert + "'RECOVERED',now(),'SUCCEEDED',now(),'t','" + RECEIPT + "',now())");
    }

    /** 권한이 없으면 42501이다. */
    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE invoices SET amount = 1", "UPDATE invoice_lines SET amount = 1", "UPDATE pricing_snapshots SET output = '{}'",
            "UPDATE receivable_movements SET amount = 1", "UPDATE receipt_movements SET amount = 1",
            "UPDATE allocations SET amount = 1", "UPDATE receipts SET gross = 1", "UPDATE audit_logs SET reason = 'x'",
            "UPDATE financial_operations SET reason = 'x'", "UPDATE payment_attempts SET amount = 1",
            "UPDATE refunds SET amount = 1", "UPDATE approval_requests SET proposal = '{}'", "UPDATE outbox_events SET payload = '{}'",
            "UPDATE close_periods SET closed_by = 'x'",
            "UPDATE payment_attempts SET kind = 'DIRECT'", "UPDATE receipts SET replaces_receipt_id = NULL", "INSERT INTO posting_gate VALUES (1, '2026-01-01')"})
    void 확정된_기록은_고칠_권한이_없다(String sql) {
        rejectsState("42501", () -> run(sql));
    }

    @Test
    void 어떤_테이블도_지울_권한이_없다() throws SQLException {
        try (var statement = db.createStatement(); var rows = statement.executeQuery("""
                SELECT string_agg(relname, ', ') FROM pg_class
                WHERE relnamespace = 'public'::regnamespace AND relkind = 'r'
                  AND (has_table_privilege(oid, 'DELETE') OR has_table_privilege(oid, 'TRUNCATE'))
                """)) {
            rows.next();
            assertThat(rows.getString(1)).isNull();
        }
    }

    private interface Sql {
        void run() throws SQLException;
    }

    private void rejects(String constraint, Sql sql) {
        assertThat(failure(sql).getServerErrorMessage().getConstraint()).isEqualTo(constraint);
    }

    private void rejectsState(String state, Sql sql) {
        assertThat(failure(sql).getSQLState()).isEqualTo(state);
    }

    /** 실패한 문장만 되돌려 그 뒤에도 이어서 시험할 수 있게 한다. */
    private PSQLException failure(Sql sql) {
        var caught = new PSQLException[1];
        assertThatThrownBy(() -> {
            var savepoint = db.setSavepoint();
            try {
                sql.run();
            } catch (PSQLException e) {
                caught[0] = e;
                if (savepointUsable()) {
                    db.rollback(savepoint);
                }
                throw e;
            }
        }).isInstanceOf(PSQLException.class);
        return caught[0];
    }

    /** 커밋이 실패하면 트랜잭션이 이미 끝나 저장점이 없다. */
    private boolean savepointUsable() throws SQLException {
        return db.unwrap(org.postgresql.core.BaseConnection.class).getTransactionState()
                != org.postgresql.core.TransactionState.IDLE;
    }

    private void run(String sql, Object... args) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute(args.length == 0 ? sql : sql.formatted(args));
        }
    }

    private void cycle(String id, int number, String start, String end) throws SQLException {
        run("INSERT INTO billing_cycles VALUES ('%s','%s',%d,'REGULAR','%s','%s','%s','%s','2026-03-02','2026-03-09','2026-03-02',"
                        + "'FINALIZED','%s',1,'2026-03-02',now(),0)",
                id, SUBSCRIPTION, number, start, end, start, "2027-01-01", TERM);
    }

    private void invoice(String id, String kind, long amount, String root, String voids, String replaces) throws SQLException {
        run("INSERT INTO invoices VALUES ('%s','%s','D-%s','%s',%d,%s,'%s',%s,%s,'%s','사유','%s','2026-03-02',now())",
                id, CYCLE, id, kind, amount, amount < 0 ? "NULL" : "'2026-03-09'", root, quote(voids), quote(replaces), SNAPSHOT, OPERATION);
        run("INSERT INTO invoice_lines VALUES ('%s',1,'%s',%d,NULL,NULL,'항목')", id, "ADJUSTMENT", amount);
    }

    private void movement(String id, int seq, String kind, long amount, long after, String invoice, String allocation,
            String reverses, String posting) throws SQLException {
        run("INSERT INTO receivable_movements VALUES ('%s','%s',%d,'%s','%s',%d,%d,%s,%s,%s,NULL,'2026-03-02','%s',now())",
                id, RECEIVABLE, seq, OPERATION, kind, amount, after, invoice, allocation, reverses, posting);
    }

    private void receipt(String id, String customer, String txn) throws SQLException {
        run("INSERT INTO receipts (id,customer_id,method,source,source_account,external_txn_id,proof_ref,received_at,gross,operation_id,recorded_at)"
                + " VALUES ('%s',%s,'CARD','fake','m','%s','p',now(),10000,'%s',now())", id, customer, txn, OPERATION);
    }

    private void receiptAgain(String id, String replaced, String txn) throws SQLException {
        run("INSERT INTO receipts (id,method,source,source_account,external_txn_id,proof_ref,received_at,gross,operation_id,recorded_at,"
                + "replaces_receipt_id) VALUES ('%s','CARD','fake','m','%s','p',now(),10000,'%s',now(),'%s')", id, txn, OPERATION, replaced);
    }

    private void returned(String id, String kind, String source, String txn) throws SQLException {
        run("INSERT INTO receipt_returns VALUES ('%s','%s','%s',1000,'%s','%s',NULL,'%s',now(),now())",
                id, RECEIPT, kind, source, txn, OPERATION);
    }

    private void heldReturn(String id, String txn) throws SQLException {
        run("INSERT INTO held_returns VALUES ('%s','%s','CHARGEBACK',20000,'fake','%s',now(),'%s')", id, RECEIPT, txn, OPERATION);
    }

    private void refund(String id, String provider) throws SQLException {
        run("INSERT INTO refunds (id,receipt_id,customer_id,amount,status,provider,provider_request_key,approval_id,reason,requested_at)"
                + " VALUES ('%s','%s','%s',1000,'REQUESTED','%s','r-1','%s','사유',now())", id, RECEIPT, CUSTOMER, provider, APPROVAL);
    }

    private void allocation(String id, long amount, String reverses) throws SQLException {
        run("INSERT INTO allocations VALUES ('%s','%s','%s','%s',%d,%s,'사유','a','%s','2026-03-02',now())",
                id, RECEIPT, RECEIVABLE, CUSTOMER, amount, reverses, OPERATION);
    }

    private void attempt(String id, int number, String status, String dispatchedAt) throws SQLException {
        run("INSERT INTO payment_attempts VALUES ('%s','%s','%s',%d,1000,'fake','%s','key-%d','%s',NULL,NULL,NULL,now(),%s,NULL)",
                id, RECEIVABLE, CUSTOMER, number, METHOD, number, status, dispatchedAt);
    }

    private static String quote(String value) {
        return value == null ? "NULL" : "'" + value + "'";
    }

    private static String id(int n) {
        return new UUID(0, n).toString();
    }
}
