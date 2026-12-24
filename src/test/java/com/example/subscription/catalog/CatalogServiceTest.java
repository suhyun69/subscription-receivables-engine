package com.example.subscription.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.example.subscription.catalog.application.CatalogService;
import com.example.subscription.catalog.application.CatalogService.NewPlan;
import com.example.subscription.catalog.application.CatalogService.NewPlanVersion;
import com.example.subscription.catalog.application.CatalogService.NewPolicyVersion;
import com.example.subscription.catalog.application.PolicyFamily;
import com.example.subscription.catalog.application.SalesStatus;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.catalog.application.port.PlanVersion.Audience;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.subscription.application.SubscriptionService;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@AutoConfigureMockMvc
class CatalogServiceTest {

    private static final Actor CATALOG = new Actor("cho", Set.of(Role.CATALOG_OPERATOR), null);
    private static final Actor OPERATOR = new Actor("kim", Set.of(Role.SUBSCRIPTION_OPERATOR), null);
    private static final LocalDate TODAY = LocalDate.of(2026, 3, 2);

    @Autowired
    CatalogService catalog;
    @Autowired
    CatalogQueries queries;
    @Autowired
    SubscriptionService subscriptions;
    @Autowired
    SubscriptionQueries subscriptionQueries;
    @Autowired
    Operations operations;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;
    @Autowired
    JsonMapper json;
    @Autowired
    MockMvc mvc;

    @Test
    @TlaInvariant("R01.R01_01_StartOnlyOnSale")
    void R01_01_고른_뒤에_판매가_중지되면_시작할_수_없다() {
        PlanId plan = plan();
        PlanVersionId version = publish(plan, 10_000, TODAY);
        assertThatThrownBy(() -> start(version)).satisfies(is(ErrorCode.INVALID_STATE));
        catalog.startSale(plan, "출시", key(), CATALOG);
        SubscriptionId started = start(version);

        assertThat(catalog.stopSale(plan, "단종", key(), CATALOG)).isEqualTo(SalesStatus.STOPPED);

        assertThatThrownBy(() -> start(version)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(jdbc.sql("SELECT count(*) FROM subscriptions").query(Long.class).single()).isEqualTo(1);
        // 이미 이용 중인 구독은 그대로다.
        assertThat(subscriptionQueries.termOn(started, TODAY).planVersionId()).isEqualTo(version);
    }

    @Test
    @TlaInvariant("R01.R01_01_StartOnlyOnSale")
    void R01_01_판매_상태를_확인한_거래가_끝날_때까지_판매가_중지되지_않는다() throws Exception {
        PlanId plan = plan();
        PlanVersionId version = publish(plan, 10_000, TODAY);
        catalog.startSale(plan, "출시", key(), CATALOG);
        var checked = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var starting = CompletableFuture.runAsync(() -> operations.execute(new OperationCommand(OperationType.START_SUBSCRIPTION,
                key(), Map.of(), OPERATOR, CustomerId.newId(), null, "가입"), Void.class, context -> {
                    queries.requireOnSale(context, version);
                    checked.countDown();
                    await(finish);
                    context.audit(new AuditEntry("TEST", "Test", UUID.randomUUID(), null, null, context.today()));
                    return null;
                }));
        await(checked);
        var stopping = CompletableFuture.supplyAsync(() -> catalog.stopSale(plan, "단종", key(), CATALOG));
        assertThatThrownBy(() -> stopping.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
        finish.countDown();
        starting.get(10, TimeUnit.SECONDS);
        assertThat(stopping.get(10, TimeUnit.SECONDS)).isEqualTo(SalesStatus.STOPPED);
    }

    @Test
    @TlaInvariant("R01.R01_02_NewPriceOnlyForTarget")
    void R01_02_UAT_03_신규_가격은_적용_시작일부터_새로_가입한_고객에게만_적용된다() {
        PlanId plan = plan();
        PlanVersionId old = publish(plan, 10_000, TODAY);
        catalog.startSale(plan, "출시", key(), CATALOG);
        SubscriptionId existing = start(old);
        LocalDate from = LocalDate.of(2026, 3, 10);
        PlanVersionId raised = publish(plan, 12_000, from);

        assertThat(queries.versionOnSale(plan, from.minusDays(1))).map(PlanVersion::id).contains(old);
        assertThat(queries.versionOnSale(plan, from)).map(PlanVersion::id).contains(raised);
        assertThatThrownBy(() -> start(raised)).satisfies(is(ErrorCode.INVALID_STATE));

        clock.moveTo(from);
        SubscriptionId joined = start(raised);
        assertThatThrownBy(() -> start(old)).satisfies(is(ErrorCode.INVALID_STATE));

        LocalDate later = from.plusYears(1);
        assertThat(queries.planVersion(subscriptionQueries.termOn(existing, later).planVersionId()).price()).isEqualTo(Money.won(10_000));
        assertThat(queries.planVersion(subscriptionQueries.termOn(joined, later).planVersionId()).price()).isEqualTo(Money.won(12_000));
    }

    @Test
    void 발행한_버전은_고칠_수_없고_발행하기_전에는_쓸_수_없다() {
        PlanId plan = plan();
        PlanVersionId draft = catalog.draftPlanVersion(plan, version(10_000, TODAY), key(), CATALOG);
        assertThatThrownBy(() -> queries.planVersion(draft)).satisfies(is(ErrorCode.NOT_FOUND));
        catalog.publishPlanVersion(draft, "출시", key(), CATALOG);
        assertThat(queries.planVersion(draft).versionNo()).isEqualTo(1);
        assertThatThrownBy(() -> catalog.publishPlanVersion(draft, "다시", key(), CATALOG)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> jdbc.sql("UPDATE plan_versions SET price = 1").update()).isInstanceOf(DataAccessException.class);
    }

    @Test
    void 지난_날부터_적용하거나_같은_날부터_적용하는_버전은_발행할_수_없다() {
        PlanId plan = plan();
        assertThatThrownBy(() -> publish(plan, 10_000, TODAY.minusDays(1))).satisfies(is(ErrorCode.INVALID_REQUEST));
        publish(plan, 10_000, TODAY);
        assertThatThrownBy(() -> publish(plan, 12_000, TODAY)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> publish(plan, -1, TODAY.plusDays(1))).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    @Test
    void 정책은_정해진_항목과_유효한_값으로만_등록한다() {
        PolicyVersionId billing = policy(PolicyFamily.BILLING, "{\"dueAfterDays\": 7}");
        assertThatThrownBy(() -> queries.billingPolicy(billing)).satisfies(is(ErrorCode.NOT_FOUND));
        catalog.publishPolicyVersion(billing, "출시", key(), CATALOG);
        assertThat(queries.billingPolicy(billing).dueAfterDays()).isEqualTo(7);
        assertThatThrownBy(() -> queries.dunningPolicy(billing)).satisfies(is(ErrorCode.NOT_FOUND));

        PolicyVersionId discount = policy(PolicyFamily.DISCOUNT, "{\"percent\": 20, \"fixedAmount\": {\"amount\": 1000}, \"cycles\": null}");
        catalog.publishPolicyVersion(discount, "출시", key(), CATALOG);
        assertThat(queries.discountPolicy(discount).fixedAmount()).isEqualTo(Money.won(1_000));
        assertThat(queries.discountPolicy(discount).cycles()).isNull();

        PolicyVersionId dunning = policy(PolicyFamily.DUNNING, "{\"retryAfterDays\": [1, 3, 7]}");
        catalog.publishPolicyVersion(dunning, "출시", key(), CATALOG);
        assertThat(queries.dunningPolicy(dunning).retryAfterDays()).containsExactly(1, 3, 7);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "BILLING  | {}",
            "BILLING  | {\"dueAfterDays\": -1}",
            "BILLING  | {\"dueAfterDays\": 7.5}",
            "BILLING  | {\"dueAfterDays\": null}",
            "BILLING  | {\"dueAfterDays\": 7, \"script\": \"x\"}",
            "DISCOUNT | {\"percent\": 101, \"fixedAmount\": {\"amount\": 0}, \"cycles\": null}",
            "DISCOUNT | {\"percent\": 10, \"fixedAmount\": null, \"cycles\": null}",
            "DISCOUNT | {\"percent\": 10, \"fixedAmount\": {\"amount\": 0}}",
            "DUNNING  | {\"retryAfterDays\": [3, 1]}",
            "DUNNING  | {\"retryAfterDays\": [null]}",
            "DUNNING  | [1, 3]"})
    void 올바르지_않은_정책은_거부한다(PolicyFamily family, String config) {
        assertThatThrownBy(() -> policy(family, config)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    @Test
    void 권한이_없거나_코드가_겹치면_등록할_수_없다() {
        var plan = new NewPlan("BASIC", "기본", "모든 콘텐츠");
        assertThatThrownBy(() -> catalog.createPlan(plan, key(), OPERATOR)).satisfies(is(ErrorCode.FORBIDDEN));
        catalog.createPlan(plan, key(), CATALOG);
        assertThatThrownBy(() -> catalog.createPlan(plan, key(), CATALOG)).satisfies(is(ErrorCode.VERSION_CONFLICT));
    }

    @Test
    void API로_요금제를_등록하고_발행하고_판매한다() throws Exception {
        String plan = id(send("/admin/plans", "{\"code\": \"P\", \"name\": \"기본\", \"serviceTerms\": \"조건\"}"));
        String version = id(send("/admin/plans/" + plan + "/versions",
                "{\"price\": 10000, \"audience\": \"NEW_SUBSCRIBERS\", \"effectiveFrom\": \"2026-03-02\"}"));
        send("/admin/plan-versions/" + version + "/publish", "{\"reason\": \"출시\"}");
        send("/admin/plans/" + plan + "/start-sale", "{\"reason\": \"출시\"}");
        assertThat(queries.versionOnSale(new PlanId(UUID.fromString(plan)), TODAY)).isPresent();
        send("/admin/plans/" + plan + "/stop-sale", "{\"reason\": \"단종\"}");
        assertThat(queries.versionOnSale(new PlanId(UUID.fromString(plan)), TODAY)).isEmpty();
        String policy = id(send("/admin/policy-versions", """
                {"family": "BILLING", "code": "B", "effectiveFrom": "2026-03-02", "config": {"dueAfterDays": 7}}"""));
        send("/admin/policy-versions/" + policy + "/publish", "{\"reason\": \"출시\"}");
        assertThat(queries.billingPolicy(new PolicyVersionId(UUID.fromString(policy))).dueAfterDays()).isEqualTo(7);
    }

    private String send(String path, String content) throws Exception {
        return mvc.perform(post(path).with(jwt().jwt(token -> token.subject("cho").claim("roles", List.of("CATALOG_OPERATOR"))))
                        .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content(content))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String id(String response) {
        return json.readTree(response).get("value").asString();
    }

    private PlanId plan() {
        return catalog.createPlan(new NewPlan(key(), "기본", "모든 콘텐츠"), key(), CATALOG);
    }

    private PlanVersionId publish(PlanId plan, long price, LocalDate from) {
        PlanVersionId draft = catalog.draftPlanVersion(plan, version(price, from), key(), CATALOG);
        return catalog.publishPlanVersion(draft, "출시", key(), CATALOG);
    }

    private static NewPlanVersion version(long price, LocalDate from) {
        return new NewPlanVersion(Money.won(price), Audience.NEW_SUBSCRIBERS, from);
    }

    private PolicyVersionId policy(PolicyFamily family, String config) {
        return catalog.draftPolicyVersion(new NewPolicyVersion(family, key(), TODAY, json.readTree(config)), key(), CATALOG);
    }

    private SubscriptionId start(PlanVersionId version) {
        var request = new NewSubscription(CustomerId.newId(), version, data.policy("BILLING", "{\"dueAfterDays\": 7}"), null,
                data.policy("DUNNING", "{\"retryAfterDays\": [1]}"));
        return subscriptions.start(request, "가입", key(), OPERATOR).id();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
