package com.example.subscription.catalog.application;

import java.time.LocalDate;
import java.util.UUID;
import java.util.function.Supplier;

import com.example.subscription.catalog.application.port.PlanVersion.Audience;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 요금제와 정책의 등록, 발행, 판매 상태(R01-01, R01-02, Q31). 버전은 등록한 뒤 내용을 확인하고 발행한다.
 * 발행은 기존 구독을 바꾸지 않는다. 기존 구독의 가격은 구독마다 요금제 변경을 예약해야 바뀐다.
 */
@Service
public class CatalogService {

    private final Operations operations;
    private final JdbcClient jdbc;
    private final PolicyConfig policyConfig;

    CatalogService(Operations operations, JdbcClient jdbc, PolicyConfig policyConfig) {
        this.operations = operations;
        this.jdbc = jdbc;
        this.policyConfig = policyConfig;
    }

    public record NewPlan(String code, String name, String serviceTerms) {
    }

    public record NewPlanVersion(Money price, Audience audience, LocalDate effectiveFrom) {
    }

    public record NewPolicyVersion(PolicyFamily family, String code, LocalDate effectiveFrom, JsonNode config) {
    }

    public PlanId createPlan(NewPlan plan, String requestKey, Actor actor) {
        requireText(plan.code(), "요금제 코드");
        requireText(plan.name(), "요금제 명칭");
        requireText(plan.serviceTerms(), "서비스 제공 조건");
        return run(OperationType.MANAGE_PLAN, plan, null, requestKey, actor, PlanId.class, context -> {
            var id = PlanId.newId();
            unique(() -> jdbc.sql("INSERT INTO plans VALUES (?, ?, ?, ?, 'PREPARING', ?)")
                    .params(id.value(), plan.code(), plan.name(), plan.serviceTerms(), SqlTime.toSql(context.recordedAt()))
                    .update());
            audit(context, "PLAN_CREATED", "Plan", id.value(), null, plan, context.today());
            return id;
        });
    }

    public PlanVersionId draftPlanVersion(PlanId planId, NewPlanVersion version, String requestKey, Actor actor) {
        if (version.price() == null || version.price().negative() || version.audience() == null
                || version.effectiveFrom() == null) {
            throw invalid("0원 이상의 가격, 적용 대상, 적용 시작일이 있어야 한다");
        }
        record Draft(PlanId planId, NewPlanVersion version) {
        }
        return run(OperationType.MANAGE_PLAN, new Draft(planId, version), null, requestKey, actor, PlanVersionId.class, context -> {
            lockSalesStatus(planId);
            var id = PlanVersionId.newId();
            jdbc.sql("""
                    INSERT INTO plan_versions
                    SELECT ?, ?, coalesce(max(version_no), 0) + 1, ?, 'MONTHLY', ?, ?, 'DRAFT', NULL, NULL, ?
                    FROM plan_versions WHERE plan_id = ?""")
                    .params(id.value(), planId.value(), version.price().amount(), version.audience().name(),
                            version.effectiveFrom(), SqlTime.toSql(context.recordedAt()), planId.value())
                    .update();
            audit(context, "PLAN_VERSION_DRAFTED", "PlanVersion", id.value(), null, version, version.effectiveFrom());
            return id;
        });
    }

    /** 발행하면 고칠 수 없다. 이미 지난 날부터 적용할 수 없고, 적용 시작일이 같은 버전은 하나다. */
    public PlanVersionId publishPlanVersion(PlanVersionId id, String reason, String requestKey, Actor actor) {
        record Publish(PlanVersionId planVersionId) {
        }
        record Draft(UUID planId, LocalDate effectiveFrom, String status) {
        }
        return run(OperationType.MANAGE_PLAN, new Publish(id), reason, requestKey, actor, PlanVersionId.class, context -> {
            String find = "SELECT plan_id, effective_from, status FROM plan_versions WHERE id = ?";
            UUID plan = jdbc.sql(find).param(id.value()).query(Draft.class).optional()
                    .orElseThrow(() -> notFound("요금제 버전")).planId();
            lockSalesStatus(new PlanId(plan));
            Draft draft = jdbc.sql(find).param(id.value()).query(Draft.class).single();
            requirePublishable(draft.status(), draft.effectiveFrom(), context);
            boolean sameDay = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM plan_versions
                                   WHERE plan_id = ? AND effective_from = ? AND status = 'PUBLISHED')""")
                    .params(plan, draft.effectiveFrom()).query(Boolean.class).single();
            if (sameDay) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "같은 날부터 적용하는 버전이 이미 발행됐다");
            }
            jdbc.sql("UPDATE plan_versions SET status = 'PUBLISHED', published_at = ?, published_by = ? WHERE id = ?")
                    .params(SqlTime.toSql(context.recordedAt()), actor.id(), id.value()).update();
            audit(context, "PLAN_VERSION_PUBLISHED", "PlanVersion", id.value(), "DRAFT", "PUBLISHED", draft.effectiveFrom());
            return id;
        });
    }

    public SalesStatus startSale(PlanId id, String reason, String requestKey, Actor actor) {
        return changeSale(id, SalesStatus.PREPARING, SalesStatus.ON_SALE, reason, requestKey, actor);
    }

    /** 시작 중인 구독이 있으면 그 거래가 끝난 뒤에 중지된다(R01-01). */
    @TlaAction("R01.StopSale")
    public SalesStatus stopSale(PlanId id, String reason, String requestKey, Actor actor) {
        return changeSale(id, SalesStatus.ON_SALE, SalesStatus.STOPPED, reason, requestKey, actor);
    }

    private SalesStatus changeSale(PlanId id, SalesStatus from, SalesStatus to, String reason, String requestKey, Actor actor) {
        record ChangeSale(PlanId planId, SalesStatus to) {
        }
        return run(OperationType.MANAGE_PLAN, new ChangeSale(id, to), reason, requestKey, actor, SalesStatus.class, context -> {
            SalesStatus current = lockSalesStatus(id);
            if (current != from) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "지금은 바꿀 수 없는 판매 상태다: " + current);
            }
            jdbc.sql("UPDATE plans SET sales_status = ? WHERE id = ?").params(to.name(), id.value()).update();
            audit(context, "PLAN_SALE_CHANGED", "Plan", id.value(), from, to, context.today());
            return to;
        });
    }

    public PolicyVersionId draftPolicyVersion(NewPolicyVersion policy, String requestKey, Actor actor) {
        requireText(policy.code(), "정책 코드");
        if (policy.family() == null || policy.effectiveFrom() == null) {
            throw invalid("정책의 종류와 적용 시작일이 있어야 한다");
        }
        String config = policyConfig.validated(policy.family(), policy.config());
        return run(OperationType.MANAGE_POLICY, policy, null, requestKey, actor, PolicyVersionId.class, context -> {
            var id = PolicyVersionId.newId();
            unique(() -> jdbc.sql("""
                    INSERT INTO policy_versions
                    SELECT ?, ?, ?, coalesce(max(version_no), 0) + 1, ?::jsonb, ?, 'DRAFT', NULL, NULL, ?
                    FROM policy_versions WHERE family = ? AND code = ?""")
                    .params(id.value(), policy.family().name(), policy.code(), config, policy.effectiveFrom(),
                            SqlTime.toSql(context.recordedAt()), policy.family().name(), policy.code())
                    .update());
            audit(context, "POLICY_VERSION_DRAFTED", "PolicyVersion", id.value(), null, policy, policy.effectiveFrom());
            return id;
        });
    }

    public PolicyVersionId publishPolicyVersion(PolicyVersionId id, String reason, String requestKey, Actor actor) {
        record Publish(PolicyVersionId policyVersionId) {
        }
        record Draft(LocalDate effectiveFrom, String status) {
        }
        return run(OperationType.MANAGE_POLICY, new Publish(id), reason, requestKey, actor, PolicyVersionId.class, context -> {
            Draft draft = jdbc.sql("SELECT effective_from, status FROM policy_versions WHERE id = ? FOR UPDATE")
                    .param(id.value()).query(Draft.class).optional().orElseThrow(() -> notFound("정책 버전"));
            requirePublishable(draft.status(), draft.effectiveFrom(), context);
            jdbc.sql("UPDATE policy_versions SET status = 'PUBLISHED', published_at = ?, published_by = ? WHERE id = ?")
                    .params(SqlTime.toSql(context.recordedAt()), actor.id(), id.value()).update();
            audit(context, "POLICY_VERSION_PUBLISHED", "PolicyVersion", id.value(), "DRAFT", "PUBLISHED", draft.effectiveFrom());
            return id;
        });
    }

    private <T> T run(OperationType type, Object payload, String reason, String requestKey, Actor actor,
            Class<T> resultType, OperationWork<T> work) {
        actor.requireAny(Role.CATALOG_OPERATOR);
        return operations.execute(new OperationCommand(type, requestKey, payload, actor, null, null, reason), resultType, work);
    }

    /** 같은 요금제를 바꾸는 처리와 이 요금제로 구독을 시작하는 처리를 한 줄로 세운다. */
    private SalesStatus lockSalesStatus(PlanId id) {
        return jdbc.sql("SELECT sales_status FROM plans WHERE id = ? FOR UPDATE").param(id.value())
                .query(SalesStatus.class).optional().orElseThrow(() -> notFound("요금제"));
    }

    private static void requirePublishable(String status, LocalDate effectiveFrom, OperationContext context) {
        if (!status.equals("DRAFT")) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 발행한 버전이다");
        }
        if (effectiveFrom.isBefore(context.today())) {
            throw invalid("적용 시작일이 이미 지났다: " + effectiveFrom);
        }
    }

    private static void audit(OperationContext context, String action, String type, UUID id, Object before, Object after,
            LocalDate effectiveDate) {
        context.audit(new AuditEntry(action, type, id, before, after, effectiveDate));
    }

    private static void unique(Supplier<Integer> insert) {
        try {
            insert.get();
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT, "같은 코드나 버전이 이미 있다");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw invalid(name + "이(가) 있어야 한다");
        }
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.INVALID_REQUEST, message);
    }

    private static BusinessException notFound(String what) {
        return new BusinessException(ErrorCode.NOT_FOUND, what + "을(를) 찾을 수 없다");
    }
}
