package com.example.subscription.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.reconciliation.application.ExternalTransaction.NewTransaction;
import com.example.subscription.reconciliation.application.ExternalTransaction.Result;
import com.example.subscription.reconciliation.application.ExternalTransaction.Type;
import com.example.subscription.reconciliation.application.ExternalTransactionService.Details;
import com.example.subscription.reconciliation.application.ExternalTransactionService.Registered;
import com.example.subscription.reconciliation.application.ReconciliationCase;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ExternalTransactionTest extends ReconciliationFixture {

    @Test
    void R09_01_수납과_같은_결제와_입금은_일치하고_차이_건이_없다() {
        cardPaid("pg-1", 10_000, scenario.opened(customer, 10_000));
        deposited(customer, "txn-1", 3_000);
        for (Details details : List.of(register(Type.CARD_PAYMENT, "pg-1", 10_000), register(Type.BANK_DEPOSIT, "txn-1", 3_000))) {
            assertThat(details.transaction().result()).isEqualTo(Result.MATCHED);
            assertThat(details.cases()).isEmpty();
        }
    }

    @Test
    void R09_01_R09_02_수납에_없는_거래는_누락이고_금액을_고치거나_수납을_만들지_않는다() {
        Details details = register(Type.CARD_PAYMENT, "pg-1", 10_000);
        assertThat(details.transaction().result()).isEqualTo(Result.DIFFERENT);
        ReconciliationCase found = details.cases().getFirst();
        assertThat(found.categories()).containsExactly(DifferenceCategory.MISSING);
        assertThat(found.amountDifference()).isEqualTo(Money.won(10_000));
        assertThat(found.internalId()).isNull();
        assertThat(received()).isZero();
    }

    @Test
    void R09_02_한_거래에_여러_유형의_차이가_있으면_모두_적는다() {
        ReceiptId receipt = deposited(null, "txn-1", 3_000);
        // 서울 날짜로 하루 앞이다.
        var given = external(Type.BANK_DEPOSIT, "txn-1", 2_500);
        Details details = register(new NewTransaction(given.source(), given.account(), given.externalTxnId(), given.type(),
                given.amount(), PAID_AT.minus(Duration.ofDays(1))));
        assertThat(details.transaction().result()).isEqualTo(Result.DIFFERENT);
        ReconciliationCase found = details.cases().getFirst();
        assertThat(found.categories()).containsExactly(DifferenceCategory.AMOUNT_MISMATCH, DifferenceCategory.TIMING_DIFFERENCE,
                DifferenceCategory.CUSTOMER_UNMATCHED);
        assertThat(found.amountDifference()).isEqualTo(Money.won(-500));
        assertThat(found.internalId()).isEqualTo(receipt.value());
        assertThat(received()).isEqualTo(3_000);
    }

    /** 명세의 순서대로 카드 3원, 계좌 2원, 정산금 2원, 수수료 1원이고 채권은 6원이다(R09_bad_netreceipt). */
    @Test
    @TlaInvariant("R09.R09_04_SettlementIsNotCustomerMoney")
    void UAT_16_R09_04_정산금과_수수료는_수납액과_미수잔액을_바꾸지_않는다() {
        ReceivableId receivable = scenario.opened(customer, 6);
        cardPaid("pg-1", 3, receivable);
        long movements = count("receivable_movements");
        // 수수료 명세는 원 결제의 번호를 그대로 쓸 수 있다.
        for (Details details : List.of(register(Type.PROVIDER_SETTLEMENT, "settle-1", 2), register(Type.PROVIDER_FEE, "pg-1", 1))) {
            assertThat(details.transaction().result()).isEqualTo(Result.NOT_CUSTOMER_MONEY);
            assertThat(details.cases()).isEmpty();
        }
        assertThat(received()).isEqualTo(3);
        assertThat(balance(receivable)).isEqualTo(3);
        assertThat(count("receivable_movements")).isEqualTo(movements);

        // 금액이 같은 고객의 입금은 정산금과 섞이지 않는다.
        deposited(customer, "txn-1", 2);
        assertThat(register(Type.BANK_DEPOSIT, "txn-1", 2).transaction().result()).isEqualTo(Result.MATCHED);
        assertThat(received()).isEqualTo(5);
        assertThat(register(Type.CARD_PAYMENT, "pg-1", 3).transaction().result()).isEqualTo(Result.MATCHED);
    }

    /** 사람이 정산금을 고객의 입금으로 잘못 등록했다(R09_bad_asdeposit). */
    @Test
    void R09_02_정산금이_고객의_입금으로_기록돼_있으면_중복으로_알린다() {
        cardPaid("pg-1", 10_000, scenario.opened(customer, 10_000));
        ReceiptId wrong = deposited(customer, "settle-1", 9_700);
        Details details = register(Type.PROVIDER_SETTLEMENT, "settle-1", 9_700);
        assertThat(details.transaction().result()).isEqualTo(Result.NOT_CUSTOMER_MONEY);
        ReconciliationCase found = details.cases().getFirst();
        assertThat(found.categories()).containsExactly(DifferenceCategory.DUPLICATE);
        assertThat(found.internalId()).isEqualTo(wrong.value());
        assertThat(found.amountDifference()).isEqualTo(Money.won(-9_700));
    }

    @Test
    void R09_01_환불과_차지백은_내부의_반환_기록과_비교한다() {
        cardPaid("pg-1", 10_000, scenario.opened(customer, 1_000));
        returned("pg-1", ReturnKind.CHARGEBACK, "c-1", 1_000);
        returned("pg-1", ReturnKind.CANCELLATION, "c-2", 2_000);
        for (Details details : List.of(register(Type.CHARGEBACK, "c-1", 1_000), register(Type.CHARGEBACK, "c-2", 2_000))) {
            assertThat(details.transaction().result()).isEqualTo(Result.MATCHED);
            assertThat(details.cases()).isEmpty();
        }
    }

    @Test
    void R09_02_환불과_차지백의_누락과_금액_차이를_찾는다() {
        cardPaid("pg-1", 10_000, scenario.opened(customer, 1_000));
        returned("pg-1", ReturnKind.CHARGEBACK, "c-1", 1_000);
        returned("pg-1", ReturnKind.CHARGEBACK, "c-2", 1_000);
        ReconciliationCase amount = register(Type.CHARGEBACK, "c-1", 1_500).cases().getFirst();
        assertThat(amount.categories()).containsExactly(DifferenceCategory.AMOUNT_MISMATCH);
        assertThat(amount.amountDifference()).isEqualTo(Money.won(500));
        assertThat(amount.internalType()).isEqualTo("ReceiptReturn");
        // 내부에 없거나, 같은 번호가 다른 종류로 기록돼 있으면 누락이다.
        for (Details details : List.of(register(Type.REFUND, "r-1", 1_000), register(Type.REFUND, "c-2", 1_000))) {
            assertThat(details.transaction().result()).isEqualTo(Result.DIFFERENT);
            assertThat(details.cases().getFirst().categories()).containsExactly(DifferenceCategory.MISSING);
        }
    }

    @Test
    void 같은_외부_거래를_동시에_등록해도_거래와_차이_건은_하나다() throws Exception {
        var given = external(Type.CARD_PAYMENT, "pg-1", 10_000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return transactions.register(given, "명세 확인", key(), KIM);
            }, pool)).toList();
            start.countDown();
            List<Registered> results = futures.stream().map(f -> f.orTimeout(30, TimeUnit.SECONDS).join()).toList();
            assertThat(results).extracting(Registered::id).containsOnly(results.getFirst().id());
            assertThat(results).extracting(Registered::created).containsOnlyOnce(true);
        }
        assertThat(count("external_transactions")).isEqualTo(1);
        assertThat(count("reconciliation_cases")).isEqualTo(1);
    }

    @Test
    void 이미_등록한_거래와_내용이_다르면_거부한다() {
        register(Type.CARD_PAYMENT, "pg-1", 10_000);
        assertThatThrownBy(() -> register(Type.CARD_PAYMENT, "pg-1", 9_000)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(count("external_transactions")).isEqualTo(1);
    }

    /** 처음 요청 뒤에 수납이 생기고 입금자가 정해져도 같은 요청 번호는 처음 결과를 돌려준다. */
    @Test
    void 같은_요청을_다시_보내면_처음_결과를_돌려준다() {
        var given = external(Type.BANK_DEPOSIT, "txn-1", 3_000);
        Registered first = transactions.register(given, "확인", "k1", KIM);
        deposited(customer, "txn-1", 3_000);
        assertThat(transactions.register(given, "확인", "k1", KIM)).isEqualTo(first);
        assertThat(count("audit_logs WHERE action = 'EXTERNAL_TRANSACTION_REPEATED'")).isZero();
    }

    @Test
    void 권한이_없거나_값이_빠지면_거부한다() {
        var valid = external(Type.CARD_PAYMENT, "pg-1", 1_000);
        var collector = new Actor("lee", Set.of(Role.COLLECTION_OPERATOR), null);
        assertThatThrownBy(() -> transactions.register(valid, null, key(), collector)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> register(external(Type.CARD_PAYMENT, " ", 1_000))).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> register(external(Type.CARD_PAYMENT, "pg-1", 0))).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> register(new NewTransaction("fake", "a", "t", Type.REFUND, Money.won(1),
                PAID_AT.plus(Duration.ofDays(2))))).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(count("external_transactions")).isZero();
    }
}
