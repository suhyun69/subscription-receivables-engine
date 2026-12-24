package com.example.subscription.payment.application;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.function.Consumer;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.port.PaymentProvider.ChargeRequest;
import com.example.subscription.payment.domain.AttemptKind;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.reconciliation.application.ExternalRequestSwitch;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

/** 백업에서 복원해 사라진 카드 결제의 등록(Q48). 결제사의 기록은 복원과 상관없이 남아 있다. */
@IntegrationTest
@Import(LedgerScenario.class)
class LostPaymentTest extends PaymentFixture {

    private static final Actor FINANCE = LedgerScenario.KIM;

    @Autowired
    ExternalRequestSwitch requests;

    @AfterEach
    void dropBackup() throws SQLException {
        asOwner("DROP SCHEMA IF EXISTS backup CASCADE");
    }

    /**
     * 등록하지 않고 켜면 같은 채권을 다시 출금한다(R08_bad_unregistered). 등록하면 요청 번호가 같고 다르고와 상관없이
     * 받을 돈이 없어 보내지 않는다.
     */
    @Test
    @TlaInvariant({"R08.NoDoubleCharge", "R08.R08_06_NoSendBeforeCheck"})
    void R08_06_시도까지_사라진_결제를_등록하고_다시_켜면_두_번_출금하지_않는다() throws SQLException {
        card();
        ReceivableId id = opened(10_000);
        backUp();
        processor.collectDue();
        String lost = last(id).requestKey();
        restore();
        assertThat(balance(id)).isEqualTo(10_000);
        assertThat(attempts(id)).isEmpty();
        processor.collectDue();
        assertThat(attempts(id)).isEmpty();

        var registered = lostPayments.register(id, lost, null, "복원 뒤 대조", key(), FINANCE);
        assertThat(registered.created()).isTrue();
        assertThat(registered.amount()).isEqualTo(Money.won(10_000));
        assertThat(registered.remaining().zero()).isTrue();
        assertThat(gate.isOpen()).isFalse();
        assertThat(last(id).kind()).isEqualTo(AttemptKind.RECOVERED);
        assertThat(last(id).requestKey()).isEqualTo(lost);
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        assertThat(jdbc.sql("SELECT external_txn_id FROM receipts").query(String.class).single())
                .isEqualTo(last(id).providerTxnId());

        requests.finishRecoveryCheck("대조 끝", key(), FINANCE);
        requests.turnOn("재개", key(), FINANCE);
        for (int day = 0; day <= 8; day++) {
            collectOn(day);
        }
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(count("receipts")).isEqualTo(1);
    }

    @Test
    void 두_번_등록해도_수납은_하나다() throws SQLException {
        card();
        ReceivableId id = opened(10_000);
        backUp();
        processor.collectDue();
        String lost = last(id).requestKey();
        restore();
        String request = key();
        var first = lostPayments.register(id, lost, null, "복원", request, FINANCE);
        assertThat(lostPayments.register(id, lost, null, "복원", request, FINANCE)).isEqualTo(first);
        var again = lostPayments.register(id, lost, null, "복원", key(), FINANCE);
        assertThat(again.created()).isFalse();
        assertThat(again.receiptId()).isEqualTo(first.receiptId());
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(count("allocations")).isEqualTo(1);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
    }

    @Test
    void 준비했거나_결과를_모르는_시도가_백업에_남아_있으면_그_시도에_반영한다() throws SQLException {
        card();
        ReceivableId prepared = opened(10_000);
        transactions.prepare(prepared);
        ReceivableId unknown = opened(20_000);
        transactions.dispatch(transactions.prepare(unknown).attempt());
        backUp();
        processor.collectDue();
        sendThenDie(last(unknown).id());
        restore();
        for (ReceivableId id : new ReceivableId[] {prepared, unknown}) {
            assertThat(lostPayments.register(id, id + "-1", null, "복원", key(), FINANCE).created()).isTrue();
            assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
            assertThat(last(id).kind()).isEqualTo(AttemptKind.AUTOMATIC);
            assertThat(collection(id).attemptsSent()).isEqualTo(1);
            assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
        }
        processor.verifyUnresolved();
        assertThat(count("receipts")).isEqualTo(2);
    }

    /** 백업보다 나중에 등록한 카드로 결제했으면 결제수단도 사라져 있다. */
    @Test
    void 결제수단까지_사라져도_등록하고_다음_결제는_사라진_번호를_다시_쓰지_않는다() throws SQLException {
        ReceivableId id = opened(10_000);
        backUp();
        card();
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        collectOn(1);
        String lost = last(id).requestKey();
        assertThat(lost).isEqualTo(id + "-2");
        restore();
        lostPayments.register(id, lost, null, "복원", key(), FINANCE);
        assertThat(last(id).paymentMethodId()).isNull();
        in(gate::markReconciled);
        in(gate::turnOn);

        on(20);
        card();
        chargeAgain(id, 3_000);
        processor.collectDue();
        assertThat(last(id).requestKey()).isEqualTo(id + "-3");
        assertThat(last(id).amount()).isEqualTo(Money.won(3_000));
        assertThat(balance(id)).isZero();
        assertThat(jdbc.sql("SELECT sum(gross)::bigint FROM receipts").query(Long.class).single()).isEqualTo(13_000);
    }

    @Test
    void 그_사이_입금으로_다_냈으면_등록한_돈은_미충당으로_남는다() throws SQLException {
        card();
        ReceivableId id = opened(10_000);
        backUp();
        processor.collectDue();
        restore();
        deposit(id, 10_000);
        lostPayments.register(id, id + "-1", null, "복원", key(), FINANCE);
        assertThat(balance(id)).isZero();
        assertThat(jdbc.sql("SELECT sum(gross - allocated)::bigint FROM receipts").query(Long.class).single()).isEqualTo(10_000);
    }

    @Test
    void 미납으로_정지된_구독도_등록하면_풀린다() throws SQLException {
        card();
        ReceivableId id = opened(10_000);
        willRespond(times(4, Behavior.DECLINE_LIMIT));
        for (int day = 0; day <= 7; day++) {
            collectOn(day);
        }
        backUp();
        payments.pay(id, key(), me);
        String lost = last(id).requestKey();
        restore();
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        lostPayments.register(id, lost, null, "복원", key(), FINANCE);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
        // 직접 냈는지 알 수 없어 횟수에 넣지만 한도를 넘기지 않는다.
        assertThat(collection(id).attemptsSent()).isEqualTo(4);
    }

    @Test
    void 시도의_종류는_바꿀_수_없고_수단이_없는_시도는_다시_등록한_것뿐이다() {
        card();
        ReceivableId id = opened(10_000);
        transactions.prepare(id);
        assertThatThrownBy(() -> jdbc.sql("UPDATE payment_attempts SET kind = 'DIRECT'").update())
                .hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> asOwner("UPDATE payment_attempts SET payment_method_id = NULL"))
                .hasMessageContaining("ck_recovered_attempt");
        assertThatThrownBy(() -> asOwner("UPDATE payment_attempts SET kind = 'RECOVERED'"))
                .hasMessageContaining("ck_recovered_attempt");
    }

    @Test
    void 결제사에서_승인이_확인되지_않으면_등록하지_않는다() {
        card();
        ReceivableId id = opened(10_000);
        String lost = id + "-1";
        refused(id, lost, ErrorCode.INVALID_STATE);
        provider.willRespond(Behavior.DECLINE_LIMIT, Behavior.KEEP_PROCESSING);
        provider.charge(new ChargeRequest(lost, "tok", Money.won(10_000)));
        refused(id, lost, ErrorCode.INVALID_STATE);
        provider.charge(new ChargeRequest(id + "-2", "tok", Money.won(10_000)));
        refused(id, id + "-2", ErrorCode.RESULT_PENDING);
        assertThat(count("receipts")).isZero();
        assertThat(attempts(id)).isEmpty();
    }

    @Test
    void 다른_채권의_번호와_권한이나_사유가_없는_요청은_거부한다() {
        card();
        ReceivableId id = opened(10_000);
        ReceivableId other = opened(10_000);
        provider.charge(new ChargeRequest(other + "-1", "tok", Money.won(10_000)));
        for (String wrong : new String[] {other + "-1", id + "-0", id + "-01", id + "-", id + "-x", id + "-99999999999", "", null}) {
            refused(id, wrong, ErrorCode.INVALID_REQUEST);
        }
        refused(ReceivableId.newId(), other + "-1", ErrorCode.INVALID_REQUEST);
        assertThatThrownBy(() -> lostPayments.register(other, other + "-1", null, " ", key(), FINANCE))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> lostPayments.register(other, other + "-1", null, "복원", key(), KIM))
                .satisfies(is(ErrorCode.FORBIDDEN));
        ReceivableId unknown = ReceivableId.newId();
        refused(unknown, unknown + "-1", ErrorCode.NOT_FOUND);
        assertThat(count("receipts")).isZero();
    }

    /** R08_bad_oldkeyonly의 순서: 채권까지 사라져 새 번호로 다시 청구한 뒤 결제사에는 옛 번호만 남아 있다. */
    @Test
    @TlaInvariant("R08.R08_06_CheckCanFinish")
    void R08_06_채권까지_사라진_결제는_새_채권을_지정하고_증빙을_남겨_등록한다() {
        card();
        String lost = ReceivableId.newId() + "-1";
        provider.charge(new ChargeRequest(lost, "tok", Money.won(10_000)));
        ReceivableId id = opened(10_000);
        ReceivableId other = opened(10_000);
        for (String missing : new String[] {null, " "}) {
            assertThatThrownBy(() -> lostPayments.register(id, lost, missing, "복원", key(), FINANCE))
                    .satisfies(is(ErrorCode.INVALID_REQUEST));
        }

        assertThat(lostPayments.register(id, lost, "계약서-1", "복원", key(), FINANCE).created()).isTrue();
        assertThat(lostPayments.register(id, lost, "계약서-1", "복원", key(), FINANCE).created()).isFalse();
        assertThatThrownBy(() -> lostPayments.register(other, lost, "계약서-1", "복원", key(), FINANCE))
                .satisfies(is(ErrorCode.INVALID_STATE));

        assertThat(balance(id)).isZero();
        assertThat(balance(other)).isEqualTo(10_000);
        assertThat(last(id).requestKey()).isEqualTo(lost);
        assertThat(jdbc.sql("SELECT proof_ref FROM receipts").query(String.class).single()).contains(lost, "계약서-1");
        processor.collectDue();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
    }

    @Test
    void 사라진_채권의_결제가_먼저_순번을_썼어도_이_채권의_사라진_결제를_등록한다() {
        card();
        String foreign = ReceivableId.newId() + "-1";
        ReceivableId id = opened(10_000);
        provider.charge(new ChargeRequest(foreign, "tok", Money.won(4_000)));
        provider.charge(new ChargeRequest(id + "-1", "tok", Money.won(6_000)));
        lostPayments.register(id, foreign, "계약서-1", "복원", key(), FINANCE);
        lostPayments.register(id, id + "-1", null, "복원", key(), FINANCE);
        assertThat(balance(id)).isZero();
        assertThat(jdbc.sql("SELECT attempt_no FROM payment_attempts ORDER BY attempt_no").query(Integer.class).list())
                .containsExactly(1, 2);
    }

    private void refused(ReceivableId id, String requestKey, ErrorCode code) {
        Consumer<Throwable> expected = is(code);
        assertThatThrownBy(() -> lostPayments.register(id, requestKey, null, "복원", key(), FINANCE)).satisfies(expected);
    }

    private static void backUp() throws SQLException {
        asOwner("""
                CREATE SCHEMA backup;
                DO $$ DECLARE t text; BEGIN
                    FOR t IN SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history' LOOP
                        EXECUTE format('CREATE TABLE backup.%I AS TABLE public.%I', t, t);
                    END LOOP;
                END $$""");
    }

    /** 백업 뒤의 자료를 모두 잃고 되돌린다. 복구 번호는 복원 절차대로 올려서 DB의 번호와 달라진다. */
    private static void restore() throws SQLException {
        asOwner("""
                SET session_replication_role = replica;
                DO $$ DECLARE t text; BEGIN
                    EXECUTE (SELECT 'TRUNCATE ' || string_agg(format('public.%I', tablename), ', ')
                             FROM pg_tables WHERE schemaname = 'backup');
                    FOR t IN SELECT tablename FROM pg_tables WHERE schemaname = 'backup' LOOP
                        EXECUTE format('INSERT INTO public.%I OVERRIDING SYSTEM VALUE TABLE backup.%I', t, t);
                    END LOOP;
                END $$;
                UPDATE external_request_gate SET recovery_epoch = -1, reconciled_epoch = -1""");
    }

    private static void asOwner(String sql) throws SQLException {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            statement.execute(sql);
        }
    }
}
