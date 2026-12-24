package com.example.subscription.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.reconciliation.application.ExternalTransaction.NewTransaction;
import com.example.subscription.reconciliation.application.ExternalTransaction.Type;
import com.example.subscription.reconciliation.application.ExternalTransactionService;
import com.example.subscription.reconciliation.application.ExternalTransactionService.Details;
import com.example.subscription.reconciliation.application.ReconciliationCaseService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** 대사 테스트가 함께 쓰는 도구. 요청마다 새 요청 번호를 쓴다. */
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
abstract class ReconciliationFixture {

    static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);
    static final Instant PAID_AT = Instant.parse("2026-03-02T00:30:00Z");

    final CustomerId customer = CustomerId.newId();

    @Autowired
    ExternalTransactionService transactions;
    @Autowired
    ReconciliationCaseService cases;
    @Autowired
    Operations operations;
    @Autowired
    Settlement settlement;
    @Autowired
    ReceiptLedger receiptLedger;
    @Autowired
    ReceiptQueries receipts;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MockMvc mvc;

    static NewTransaction external(Type type, String transaction, long amount) {
        boolean bank = type == Type.BANK_DEPOSIT || type == Type.PROVIDER_SETTLEMENT;
        return new NewTransaction(bank ? "bank" : "fake", "account-1", transaction, type, Money.won(amount), PAID_AT);
    }

    Details register(NewTransaction transaction) {
        return transactions.details(transactions.register(transaction, "명세 확인", key(), KIM).id(), KIM);
    }

    Details register(Type type, String transaction, long amount) {
        return register(external(type, transaction, amount));
    }

    /** 결제 결과를 확인한 거래. 결제 모듈이 하는 것처럼 포트를 부른다. */
    ReceiptId cardPaid(String transaction, long amount, ReceivableId target) {
        var receipt = new NewReceipt(customer, NewReceipt.Method.CARD, "fake", "account-1", transaction, null, "proof", PAID_AT,
                Money.won(amount));
        return operations.execute(new OperationCommand(OperationType.RESOLVE_PAYMENT, key(), receipt, Actor.system("payment"),
                customer, BusinessTime.dateOf(PAID_AT), null), ReceiptId.class,
                context -> settlement.settleConfirmedPayment(context, receipt, target));
    }

    /** @param owner 입금자를 모르면 {@code null} */
    ReceiptId deposited(CustomerId owner, String transaction, long amount) {
        var receipt = new NewReceipt(owner, NewReceipt.Method.BANK_TRANSFER, "bank", "account-1", transaction, null, "proof",
                PAID_AT, Money.won(amount));
        return operations.execute(new OperationCommand(OperationType.RECORD_RECEIPT, key(), receipt, KIM, owner,
                BusinessTime.dateOf(PAID_AT), "입금 확인"), ReceiptId.class,
                context -> receiptLedger.record(context, receipt).id());
    }

    /** 카드사가 되찾아 간 돈을 기록한다. 쓸 수 있는 금액 안에서만 쓴다. */
    void returned(String payment, ReceiptLedger.ReturnKind kind, String transaction, long amount) {
        ReceiptId receipt = receipts.findByTransaction("fake", "account-1", payment).orElseThrow().id();
        var confirmed = new ReceiptLedger.Return(kind, Money.won(amount), "fake", transaction, null, PAID_AT);
        operations.execute(new OperationCommand(OperationType.RECORD_CHARGEBACK, key(), confirmed, Actor.system("refund"),
                customer, BusinessTime.dateOf(PAID_AT), null), Boolean.class,
                context -> receiptLedger.confirmReturn(context, receipt, confirmed));
    }

    <T> T inOperation(OperationType type, Actor actor, Class<T> result, Function<OperationContext, T> work) {
        return operations.execute(new OperationCommand(type, key(), "내용", actor, null, null, "사유"), result, work::apply);
    }

    long received() {
        return jdbc.sql("SELECT coalesce(sum(gross), 0)::bigint FROM receipts").query(Long.class).single();
    }

    long balance(ReceivableId id) {
        return receivables.get(id).balance().amount();
    }

    long count(String from) {
        return jdbc.sql("SELECT count(*) FROM " + from).query(Long.class).single();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }

    ResultActions send(String path, String role, String key, String body) throws Exception {
        return mvc.perform(post(path).with(as("kim", role)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
