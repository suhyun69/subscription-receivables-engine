package com.example.subscription.catalog.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.DunningPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 발행된 요금제와 정책을 읽는다. 발행하지 않은 버전은 없는 것으로 다룬다. */
@Repository
class CatalogStore implements CatalogQueries {

    private static final String PUBLISHED_VERSION = """
            SELECT v.id, v.plan_id, v.version_no, v.price, v.audience, v.effective_from, p.sales_status
            FROM plan_versions v JOIN plans p ON p.id = v.plan_id WHERE v.status = 'PUBLISHED'""";

    private final JdbcClient jdbc;
    private final PolicyConfig config;

    CatalogStore(JdbcClient jdbc, PolicyConfig config) {
        this.jdbc = jdbc;
        this.config = config;
    }

    @Override
    public PlanVersion planVersion(PlanVersionId id) {
        return jdbc.sql(PUBLISHED_VERSION + " AND v.id = ?").param(id.value()).query(CatalogStore::map).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "발행된 요금제 버전을 찾을 수 없다"));
    }

    @Override
    public Optional<PlanVersion> versionOnSale(PlanId planId, LocalDate date) {
        return jdbc.sql(PUBLISHED_VERSION + """
                 AND v.plan_id = ? AND p.sales_status = 'ON_SALE' AND v.effective_from <= ?
                ORDER BY v.effective_from DESC, v.version_no DESC LIMIT 1""")
                .params(planId.value(), date).query(CatalogStore::map).optional();
    }

    /** 판매 중지는 같은 행을 고치므로 이 거래가 끝날 때까지 기다린다. */
    @Override
    public void requireOnSale(OperationContext context, PlanVersionId id) {
        String status = jdbc.sql("""
                SELECT p.sales_status FROM plans p
                WHERE p.id = (SELECT v.plan_id FROM plan_versions v WHERE v.id = ? AND v.status = 'PUBLISHED')
                FOR SHARE""").param(id.value()).query(String.class).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "발행된 요금제 버전을 찾을 수 없다"));
        if (!status.equals(SalesStatus.ON_SALE.name())) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "판매 중인 요금제가 아니다");
        }
    }

    @Override
    public BillingPolicy billingPolicy(PolicyVersionId id) {
        return policy(id, PolicyFamily.BILLING, BillingPolicy.class);
    }

    @Override
    public DiscountPolicy discountPolicy(PolicyVersionId id) {
        return policy(id, PolicyFamily.DISCOUNT, DiscountPolicy.class);
    }

    @Override
    public DunningPolicy dunningPolicy(PolicyVersionId id) {
        return policy(id, PolicyFamily.DUNNING, DunningPolicy.class);
    }

    private <T> T policy(PolicyVersionId id, PolicyFamily family, Class<T> type) {
        String stored = jdbc.sql("""
                SELECT config::text FROM policy_versions WHERE id = ? AND family = ? AND status = 'PUBLISHED'""")
                .params(id.value(), family.name()).query(String.class).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "발행된 정책 버전을 찾을 수 없다: " + family));
        return config.read(stored, type);
    }

    private static PlanVersion map(ResultSet row, int number) throws SQLException {
        return new PlanVersion(new PlanVersionId(row.getObject("id", UUID.class)),
                new PlanId(row.getObject("plan_id", UUID.class)), row.getInt("version_no"), Money.won(row.getLong("price")),
                PlanVersion.Audience.valueOf(row.getString("audience")), row.getObject("effective_from", LocalDate.class),
                row.getString("sales_status").equals(SalesStatus.ON_SALE.name()));
    }
}
