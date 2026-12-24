package com.example.subscription.billing;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.DunningPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * 같은 단계의 다른 작업이 만드는 조회를 DB에서 바로 읽어 대신한다. {@code FakePorts}에는 없는 것들이다.
 * 실제 구현이 병합되면 그것이 쓰이고, 네 모듈이 모두 병합되면 이 파일을 지운다.
 */
@Configuration
class BillingTestPorts {

    @Bean
    @Fallback
    SubscriptionQueries billingTestSubscriptions(JdbcClient jdbc) {
        return new SubscriptionQueries() {
            @Override
            public Subscription get(SubscriptionId id) {
                return jdbc.sql("SELECT * FROM subscriptions WHERE id = ?").param(id.value())
                        .query((row, number) -> new Subscription(id, new CustomerId(uuid(row, "customer_id")),
                                SubscriptionStatus.valueOf(row.getString("status")), date(row, "joined_on"),
                                row.getInt("anchor_day"), row.getInt("next_cycle_number"), date(row, "next_service_start"),
                                row.getLong("version"))).single();
            }

            @Override
            public SubscriptionTerm termOn(SubscriptionId id, LocalDate date) {
                return jdbc.sql("""
                        SELECT * FROM subscription_terms WHERE subscription_id = ? AND effective_from <= ?
                        ORDER BY seq DESC LIMIT 1""").params(id.value(), date)
                        .query((row, number) -> new SubscriptionTerm(uuid(row, "id"),
                                new PlanVersionId(uuid(row, "plan_version_id")), policy(row, "billing_policy_id"),
                                policy(row, "discount_policy_id"), policy(row, "dunning_policy_id"),
                                date(row, "effective_from"))).single();
            }

            @Override
            public List<Subscription> findByCustomer(CustomerId customerId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Subscription> findDueForBilling(LocalDate date, int limit) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean hasUnappliedChange(SubscriptionId id, LocalDate date) {
                return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM scheduled_changes WHERE subscription_id = ? AND effective_date <= ?
                                       AND status IN ('SCHEDULED', 'HELD'))""").params(id.value(), date)
                        .query(Boolean.class).single();
            }
        };
    }

    @Bean
    @Fallback
    CatalogQueries billingTestCatalog(JdbcClient jdbc, JsonMapper json) {
        return new CatalogQueries() {
            @Override
            public PlanVersion planVersion(PlanVersionId id) {
                return jdbc.sql("SELECT * FROM plan_versions WHERE id = ?").param(id.value())
                        .query((row, number) -> new PlanVersion(id, new PlanId(uuid(row, "plan_id")), row.getInt("version_no"),
                                Money.won(row.getLong("price")), PlanVersion.Audience.valueOf(row.getString("audience")),
                                date(row, "effective_from"), true)).single();
            }

            @Override
            public Optional<PlanVersion> versionOnSale(PlanId planId, LocalDate date) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void requireOnSale(OperationContext context, PlanVersionId id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public BillingPolicy billingPolicy(PolicyVersionId id) {
                return config(id, BillingPolicy.class);
            }

            @Override
            public DiscountPolicy discountPolicy(PolicyVersionId id) {
                return config(id, DiscountPolicy.class);
            }

            @Override
            public DunningPolicy dunningPolicy(PolicyVersionId id) {
                return config(id, DunningPolicy.class);
            }

            private <T> T config(PolicyVersionId id, Class<T> type) {
                return json.readValue(jdbc.sql("SELECT config::text FROM policy_versions WHERE id = ?").param(id.value())
                        .query(String.class).single(), type);
            }
        };
    }

    @Bean
    @Fallback
    ReceivableQueries billingTestReceivables(JdbcClient jdbc) {
        return new ReceivableQueries() {
            @Override
            public Optional<Receivable> findByCycle(CycleId cycleId) {
                return jdbc.sql("SELECT * FROM receivables WHERE cycle_id = ?").param(cycleId.value())
                        .query((row, number) -> new Receivable(new ReceivableId(uuid(row, "id")), cycleId,
                                new SubscriptionId(uuid(row, "subscription_id")), new CustomerId(uuid(row, "customer_id")),
                                date(row, "due_date"), row.getBoolean("zero_charge"), row.getBoolean("disputed"),
                                Money.won(row.getLong("principal")), Money.won(row.getLong("allocated")),
                                Money.won(row.getLong("written_off")), Money.won(row.getLong("balance")))).optional();
            }

            @Override
            public Receivable get(ReceivableId id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Receivable> outstandingOf(CustomerId customerId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Money outstandingTotal(SubscriptionId subscriptionId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Movement> movements(ReceivableId id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Money balanceAsOf(ReceivableId id, LocalDate asOf, Instant knownAt) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Bean
    @Fallback
    ReceiptQueries billingTestReceipts(JdbcClient jdbc) {
        return new ReceiptQueries() {
            @Override
            public Receipt get(ReceiptId id) {
                return jdbc.sql("SELECT * FROM receipts WHERE id = ?").param(id.value())
                        .query((row, number) -> new Receipt(id, new CustomerId(uuid(row, "customer_id")),
                                NewReceipt.Method.valueOf(row.getString("method")), row.getString("source"),
                                row.getString("source_account"), row.getString("external_txn_id"), row.getString("payer_name"),
                                SqlTime.get(row, "received_at"), Money.won(row.getLong("gross")),
                                Money.won(row.getLong("returned")), Money.won(row.getLong("allocated")),
                                Money.won(row.getLong("reserved")))).single();
            }

            @Override
            public List<Allocation> effectiveAllocationsOf(ReceivableId receivableId) {
                return jdbc.sql("""
                        SELECT a.*, a.amount + coalesce((SELECT sum(r.amount) FROM allocations r
                                                         WHERE r.reverses_allocation_id = a.id), 0) AS effective
                        FROM allocations a WHERE a.receivable_id = ? AND a.reverses_allocation_id IS NULL
                        ORDER BY a.recorded_at DESC""").param(receivableId.value())
                        .query((row, number) -> new Allocation(new AllocationId(uuid(row, "id")),
                                new ReceiptId(uuid(row, "receipt_id")), receivableId, Money.won(row.getLong("amount")), null,
                                Money.won(row.getLong("effective")), row.getString("reason"), row.getString("actor_id"),
                                SqlTime.get(row, "recorded_at"))).list()
                        .stream().filter(allocation -> allocation.effective().positive()).toList();
            }

            @Override
            public Optional<Receipt> findByTransaction(String source, String sourceAccount, String externalTxnId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Receipt> findByCustomer(CustomerId customerId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Allocation> allocationsOf(ReceiptId receiptId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Allocation allocation(AllocationId id) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return row.getObject(column, UUID.class);
    }

    private static LocalDate date(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDate.class);
    }

    private static PolicyVersionId policy(ResultSet row, String column) throws SQLException {
        UUID id = uuid(row, column);
        return id == null ? null : new PolicyVersionId(id);
    }
}
