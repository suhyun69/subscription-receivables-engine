package com.example.subscription.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.reconciliation.application.ExternalRequestSwitch;
import com.example.subscription.reconciliation.application.ExternalTransaction.Type;
import com.example.subscription.reconciliation.application.ReconciliationCase.Status;
import com.example.subscription.reconciliation.application.ReconciliationCase;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ReconciliationCaseTest extends ReconciliationFixture {

    private static final String FINANCE = "FINANCE_OPERATOR";

    @Autowired
    ReconciliationCases port;
    @Autowired
    MutableClock clock;
    @Autowired
    ExternalRequestSwitch requests;

    @Test
    void R09_03_담당자와_원인과_조치가_있어야_종료하고_조사_과정이_모두_남는다() {
        CaseId id = missing("pg-1");
        assertThatThrownBy(() -> investigate(id, "원인", null)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> close(id, "원인", "조치")).satisfies(is(ErrorCode.INVALID_STATE));

        assertThat(cases.assign(id, "lee", null, key(), KIM).status()).isEqualTo(Status.OPEN);
        assertThatThrownBy(() -> close(id, "원인", "조치")).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(investigate(id, "웹훅 누락으로 추정", null).status()).isEqualTo(Status.INVESTIGATING);
        assertThatThrownBy(() -> close(id, null, " ")).satisfies(is(ErrorCode.INVALID_REQUEST));
        investigate(id, "웹훅 서명 오류", null);

        clock.advance(Duration.ofHours(1));
        registered("pg-1", 1_000);
        ReconciliationCase closed = close(id, null, "수납 등록");
        assertThat(closed.status()).isEqualTo(Status.CLOSED);
        assertThat(closed.owner()).isEqualTo("lee");
        assertThat(closed.cause()).isEqualTo("웹훅 서명 오류");
        assertThat(closed.resolution()).isEqualTo("수납 등록");
        assertThat(closed.closedAt()).isEqualTo(clock.instant());

        assertThatThrownBy(() -> investigate(id, "다른 원인", null)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> cases.assign(id, "park", null, key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(cases.get(id, KIM)).isEqualTo(closed);
        assertThat(jdbc.sql("""
                SELECT action || ':' || coalesce(after_value->>'cause', '-') FROM audit_logs
                WHERE entity_type = 'ReconciliationCase' AND entity_id = ? ORDER BY recorded_at, xmin::text::bigint""")
                .param(id.value()).query(String.class).list())
                .containsExactly("CASE_OPENED:-", "CASE_ASSIGNED:-", "CASE_INVESTIGATED:웹훅 누락으로 추정",
                        "CASE_INVESTIGATED:웹훅 서명 오류", "CASE_CLOSED:웹훅 서명 오류");
    }

    @Test
    void R09_02_유형이_없는_차이는_만들거나_남길_수_없고_조사하며_바꿀_수_있다() {
        assertThatThrownBy(() -> open(EnumSet.noneOf(DifferenceCategory.class))).satisfies(is(ErrorCode.INVALID_REQUEST));
        CaseId id = missing("pg-1");
        cases.assign(id, "lee", null, key(), KIM);
        assertThatThrownBy(() -> cases.investigate(id, List.of(), null, null, null, key(), KIM))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThat(cases.investigate(id, List.of(DifferenceCategory.TIMING_DIFFERENCE, DifferenceCategory.DUPLICATE), null, null,
                null, key(), KIM).categories())
                .containsExactly(DifferenceCategory.DUPLICATE, DifferenceCategory.TIMING_DIFFERENCE);
    }

    @Test
    void 다른_모듈이_등록한_차이는_그_거래와_함께_저장되거나_사라진다() {
        CaseId id = open(EnumSet.of(DifferenceCategory.TIMING_DIFFERENCE));
        ReconciliationCase saved = cases.get(id, KIM);
        assertThat(saved.internalType()).isEqualTo("PaymentAttempt");
        assertThat(saved.amountDifference()).isEqualTo(Money.won(1_000));
        assertThat(saved.externalTransactionId()).isNull();

        assertThatThrownBy(() -> inOperation(OperationType.RESOLVE_PAYMENT, Actor.system("payment"), CaseId.class, context -> {
            port.open(context, Set.of(DifferenceCategory.MISSING), "PaymentAttempt", UUID.randomUUID(), null, "내용");
            throw new IllegalStateException("실패");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(count("reconciliation_cases")).isEqualTo(1);
    }

    @Test
    void 목록은_끝나지_않은_것만_오래된_순서로_주고_담당자와_상태로_거른다() {
        CaseId first = missing("pg-1");
        clock.advance(Duration.ofMinutes(1));
        CaseId second = missing("pg-2");
        clock.advance(Duration.ofMinutes(1));
        CaseId third = missing("pg-3");
        cases.assign(first, "lee", null, key(), KIM);
        cases.assign(second, "lee", null, key(), KIM);
        investigate(first, "원인", "조치");
        registered("pg-1", 1_000);
        close(first, null, null);

        assertThat(ids(null, null, null)).containsExactly(second, third);
        assertThat(ids(null, "lee", null)).containsExactly(second);
        assertThat(ids(Status.CLOSED, null, null)).containsExactly(first);
        assertThat(ids(null, null, second)).containsExactly(third);
    }

    @Test
    void API로_등록하고_담당자를_정하고_조사하고_종료한다() throws Exception {
        String transaction = """
                {"source": "fake", "account": "account-1", "externalTxnId": "pg-1", "type": "CARD_PAYMENT", "amount": 10000,
                 "occurredAt": "2026-03-02T00:30:00Z", "reason": "결제사 명세"}""";
        String body = send("/admin/external-transactions", FINANCE, "k1", transaction).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.result").value("DIFFERENT"))
                .andExpect(jsonPath("$.cases[0].categories[0]").value("MISSING"))
                .andReturn().getResponse().getContentAsString();
        String path = "/admin/reconciliation-cases/" + JsonPath.read(body, "$.cases[0].id.value");
        send(path + "/assign", FINANCE, "k2", "{\"owner\": \"lee\"}").andExpect(jsonPath("$.owner").value("lee"));
        send(path + "/investigate", FINANCE, "k3", "{\"cause\": \"웹훅 누락\"}")
                .andExpect(jsonPath("$.status").value("INVESTIGATING"));
        send(path + "/close", FINANCE, "k4", "{}").andExpect(status().isBadRequest());
        send(path + "/close", FINANCE, "k5", "{\"resolution\": \"수납 등록\"}").andExpect(status().isConflict());
        registered("pg-1", 10_000);
        send(path + "/close", FINANCE, "k5", "{\"resolution\": \"수납 등록\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        mvc.perform(get(path).with(as("kim", FINANCE))).andExpect(jsonPath("$.resolution").value("수납 등록"));
        mvc.perform(get("/admin/reconciliation-cases").param("status", "CLOSED").with(as("kim", FINANCE)))
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/admin/external-transactions/{id}", (String) JsonPath.read(body, "$.transaction.id"))
                .with(as("kim", FINANCE))).andExpect(jsonPath("$.cases[0].status").value("CLOSED"));

        send("/admin/external-transactions", "COLLECTION_OPERATOR", "k6", transaction).andExpect(status().isForbidden());
        send(path + "/assign", "SUPPORT_READONLY", "k7", "{\"owner\": \"lee\"}").andExpect(status().isForbidden());
        mvc.perform(get(path).with(as("kim", "SUPPORT_READONLY"))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/reconciliation-cases/{id}", UUID.randomUUID()).with(as("kim", FINANCE)))
                .andExpect(status().isNotFound());
    }

    /** R08_bad_unregistered의 순서: 받은 결제를 등록하지 않은 채 대조를 끝내고 다시 결제한다. */
    @Test
    @TlaInvariant("R08.NoDoubleCharge")
    void 수납이_없는_카드_결제_누락은_유형을_바꿔도_종료하거나_대조를_끝낼_수_없다() {
        CaseId id = missing("pg-1");
        cases.assign(id, "lee", null, key(), KIM);
        investigate(id, "웹훅 누락", "확인함");
        assertThatThrownBy(() -> close(id, null, null)).satisfies(is(ErrorCode.INVALID_STATE));
        cases.investigate(id, List.of(DifferenceCategory.TIMING_DIFFERENCE), null, null, null, key(), KIM);
        assertThatThrownBy(() -> close(id, null, null)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> requests.finishRecoveryCheck("대조 끝", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));

        registered("pg-1", 1_000);
        assertThat(close(id, null, null).status()).isEqualTo(Status.CLOSED);
        assertThat(requests.finishRecoveryCheck("대조 끝", key(), KIM).unresolvedMissing()).isZero();
    }

    @Test
    void 카드_결제가_아닌_누락은_수납이_없어도_종료할_수_있다() {
        CaseId id = register(Type.BANK_DEPOSIT, "txn", 1_000).cases().getFirst().id();
        cases.assign(id, "lee", null, key(), KIM);
        investigate(id, "은행이 되돌린 입금", "등록하지 않음");
        assertThat(close(id, null, null).status()).isEqualTo(Status.CLOSED);
    }

    private void registered(String transaction, long amount) {
        cardPaid(transaction, amount, scenario.opened(customer, amount));
    }

    private CaseId missing(String transaction) {
        return register(Type.CARD_PAYMENT, transaction, 1_000).cases().getFirst().id();
    }

    private CaseId open(Set<DifferenceCategory> categories) {
        return inOperation(OperationType.RESOLVE_PAYMENT, Actor.system("payment"), CaseId.class, context -> port.open(context,
                categories, "PaymentAttempt", UUID.randomUUID(), Money.won(1_000), "실패로 확정한 결제가 성공으로 확인됐다"));
    }

    private ReconciliationCase investigate(CaseId id, String cause, String resolution) {
        return cases.investigate(id, null, cause, resolution, null, key(), KIM);
    }

    private ReconciliationCase close(CaseId id, String cause, String resolution) {
        return cases.close(id, cause, resolution, null, key(), KIM);
    }

    private List<CaseId> ids(Status status, String owner, CaseId after) {
        return cases.list(status, owner, after, KIM).stream().map(ReconciliationCase::id).toList();
    }
}
