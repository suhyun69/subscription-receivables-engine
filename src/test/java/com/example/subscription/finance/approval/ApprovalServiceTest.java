package com.example.subscription.finance.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.ApprovedAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.operation.OperationRunner;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class ApprovalServiceTest {

    private static final Actor REQUESTER = new Actor("kim", Set.of(Role.FINANCE_OPERATOR, Role.APPROVER), null);
    private static final Actor APPROVER = new Actor("lee", Set.of(Role.APPROVER), null);

    private final CustomerId customer = CustomerId.newId();
    private final UUID target = UUID.randomUUID();

    @Autowired
    OperationRunner operations;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;

    ApprovalService approvals;

    record Proposal(UUID target, long amount) {
    }

    /** 실행할 때마다 변경 이력을 남기는 거래. 근거는 그 고객의 다른 거래 수라 거래가 하나 늘면 달라진다. */
    private final class RecordingAction implements ApprovedAction<Proposal> {

        @Override
        public ApprovalType type() {
            return ApprovalType.WRITE_OFF;
        }

        @Override
        public Class<Proposal> proposalType() {
            return Proposal.class;
        }

        @Override
        public void validate(OperationContext context, Proposal proposal) {
            context.requireCustomer(customer);
            if (proposal.amount() <= 0) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "금액은 0보다 커야 한다");
            }
        }

        @Override
        public String observedState(Proposal proposal) {
            return "changes=" + countAudits("OTHER_CHANGE");
        }

        @Override
        public void execute(OperationContext context, Proposal proposal) {
            context.audit(new AuditEntry("EXECUTED", "Test", proposal.target(), null, proposal, context.today()));
        }
    }

    @BeforeEach
    void setUp() {
        approvals = new ApprovalService(operations, jdbc, json, List.of(new RecordingAction()));
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인된_내용_그대로_실행하고_승인과_거래를_연결한다() {
        Approval approved = approvals.approve(request(3_000).id(), "확인", "a", APPROVER);
        assertThat(approved.status()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(approved.decidedBy()).isEqualTo("lee");
        assertThat(countAudits("EXECUTED")).isZero();

        Approval executed = approvals.execute(approved.id(), "x", REQUESTER);

        assertThat(executed.status()).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(jdbc.sql("""
                SELECT a.after_value ->> 'amount' || ':' || a.reason || ':' || (a.approval_id = o.approval_id)
                FROM audit_logs a JOIN financial_operations o ON o.id = a.operation_id
                WHERE a.action = 'EXECUTED' AND o.id = ?""").param(executed.executedOperationId().value())
                .query(String.class).single()).isEqualTo("3000:회수 불가:true");
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_서로_다른_요청으로_동시에_실행해도_한_번만_실행된다() {
        Approval approved = approvals.approve(request(3_000).id(), "확인", "a", APPROVER);
        var start = new CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var futures = IntStream.range(0, 6).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                    approvals.execute(approved.id(), "x" + i, REQUESTER);
                    return true;
                } catch (BusinessException e) {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_APPROVED);
                    return false;
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }, pool)).toList();
            start.countDown();
            assertThat(futures.stream().map(CompletableFuture::join)).containsOnlyOnce(true);
        }
        assertThat(countAudits("EXECUTED")).isEqualTo(1);
    }

    @Test
    void 같은_요청_번호로_다시_실행하면_이전_결과를_받는다() {
        Approval approved = approvals.approve(request(3_000).id(), "확인", "a", APPROVER);
        Approval first = approvals.execute(approved.id(), "x", REQUESTER);
        assertThat(approvals.execute(approved.id(), "x", REQUESTER)).isEqualTo(first);
        assertThat(countAudits("EXECUTED")).isEqualTo(1);
    }

    @Test
    void 자기가_요청한_것은_승인하거나_거절할_수_없다() {
        Approval requested = request(3_000);
        assertThatThrownBy(() -> approvals.approve(requested.id(), "확인", "a", REQUESTER)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> approvals.reject(requested.id(), "확인", "b", REQUESTER)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThat(approvals.get(requested.id()).status()).isEqualTo(ApprovalStatus.PENDING);
    }

    @Test
    void 권한이_없으면_요청도_승인도_실행도_할_수_없다() {
        var support = new Actor("park", Set.of(Role.SUPPORT_READONLY), null);
        assertThatThrownBy(() -> request(support, 3_000)).satisfies(is(ErrorCode.FORBIDDEN));
        Approval requested = request(3_000);
        assertThatThrownBy(() -> approvals.approve(requested.id(), "확인", "a", support)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> approvals.execute(requested.id(), "x", support)).satisfies(is(ErrorCode.FORBIDDEN));
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_승인한_뒤_금액이_바뀌면_실행하지_않고_다시_승인받게_한다() {
        Approval approved = approvals.approve(request(3_000).id(), "확인", "a", APPROVER);
        changeSomethingElse();

        assertThat(approvals.execute(approved.id(), "x", REQUESTER).status()).isEqualTo(ApprovalStatus.STALE);
        assertThat(countAudits("EXECUTED")).isZero();
        assertThatThrownBy(() -> approvals.execute(approved.id(), "y", REQUESTER)).satisfies(is(ErrorCode.NOT_APPROVED));
        assertThatThrownBy(() -> approvals.approve(approved.id(), "확인", "z", APPROVER)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    void 요청한_뒤_금액이_바뀌면_승인되지_않는다() {
        Approval requested = request(3_000);
        changeSomethingElse();
        assertThat(approvals.approve(requested.id(), "확인", "a", APPROVER).status()).isEqualTo(ApprovalStatus.STALE);
    }

    @Test
    void 승인되지_않았거나_거절되거나_거둔_것은_실행할_수_없다() {
        Approval pending = request(1);
        Approval rejected = approvals.reject(request(2).id(), "근거 부족", "r", APPROVER);
        Approval cancelled = approvals.cancel(request(3).id(), "c", REQUESTER);
        for (Approval approval : List.of(pending, rejected, cancelled)) {
            assertThatThrownBy(() -> approvals.execute(approval.id(), "x" + approval.id(), REQUESTER))
                    .satisfies(is(ErrorCode.NOT_APPROVED));
        }
        assertThat(approvals.findByStatus(ApprovalStatus.PENDING, 10)).containsExactly(pending);
    }

    @Test
    void 남의_요청은_거둘_수_없고_잘못된_내용은_요청할_수_없다() {
        Approval requested = request(3_000);
        assertThatThrownBy(() -> approvals.cancel(requested.id(), "c", APPROVER)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> request(0)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    private Approval request(long amount) {
        return request(REQUESTER, amount);
    }

    private Approval request(Actor actor, long amount) {
        return approvals.request(ApprovalType.WRITE_OFF, customer, target, new Proposal(target, amount), "회수 불가",
                UUID.randomUUID().toString(), actor);
    }

    private void changeSomethingElse() {
        operations.execute(new OperationCommand(OperationType.ALLOCATE, UUID.randomUUID().toString(), Map.of(), REQUESTER,
                customer, null, null), Void.class, context -> {
                    context.audit(new AuditEntry("OTHER_CHANGE", "Test", target, null, null, context.today()));
                    return null;
                });
    }

    private long countAudits(String action) {
        return jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = ?").param(action).query(Long.class).single();
    }

    private static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
