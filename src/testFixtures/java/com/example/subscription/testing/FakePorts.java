package com.example.subscription.testing;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.ServicePeriod;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.PostingCalendar;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 아직 병합되지 않은 모듈을 대신하는 메모리 구현. 실제 빈이 생기면 저절로 빠진다.
 * 테스트가 필요한 값을 넣거나 불린 내용을 확인할 때는 구현 타입으로 주입받지 말고, 실제 구현이 들어와도
 * 통과하도록 결과로 확인한다. 구현 타입을 꼭 써야 하면 그 모듈이 병합될 때 함께 고친다.
 */
@AutoConfiguration
public class FakePorts {

    @Bean
    @ConditionalOnMissingBean(PostingCalendar.class)
    FakePostingCalendar fakePostingCalendar() {
        return new FakePostingCalendar();
    }

    @Bean
    @ConditionalOnMissingBean(CycleCalculator.class)
    FakeCycleCalculator fakeCycleCalculator() {
        return new FakeCycleCalculator();
    }

    @Bean
    @ConditionalOnMissingBean(BillingQueries.class)
    FakeBillingQueries fakeBillingQueries() {
        return new FakeBillingQueries();
    }

    @Bean
    @ConditionalOnMissingBean(CollectionSchedule.class)
    FakeCollectionSchedule fakeCollectionSchedule() {
        return new FakeCollectionSchedule();
    }

    @Bean
    @ConditionalOnMissingBean(ReconciliationCases.class)
    FakeReconciliationCases fakeReconciliationCases() {
        return new FakeReconciliationCases();
    }

    /** 마감 상태를 메모리에 둔다. 마감과 거래의 경합은 막지 못한다. */
    public static final class FakePostingCalendar implements PostingCalendar, Resettable {

        private volatile LocalDate closedThrough = LocalDate.MIN;

        public void closeThrough(LocalDate date) {
            closedThrough = date;
        }

        @Override
        public LocalDate lockPostingDate(LocalDate occurredOn) {
            return occurredOn.isAfter(closedThrough) ? occurredOn : closedThrough.plusDays(1);
        }

        @Override
        public void reset() {
            closedThrough = LocalDate.MIN;
        }
    }

    /** 보정 회차와 일할 계산과 할인이 없는 단순한 계산. 금액이 정확해야 하는 테스트에는 쓰지 않는다. */
    public static final class FakeCycleCalculator implements CycleCalculator {

        @Override
        public CyclePlan plan(int cycleNumber, LocalDate serviceStart, int anchorDay, BillingPolicy policy) {
            YearMonth month = YearMonth.from(serviceStart).plusMonths(1);
            var period = new ServicePeriod(serviceStart, month.atDay(Math.min(anchorDay, month.lengthOfMonth())));
            return new CyclePlan(cycleNumber, period, period, false, serviceStart,
                    serviceStart.plusDays(policy.dueAfterDays()), serviceStart);
        }

        @Override
        public PricedCharge price(PlanVersion plan, DiscountPolicy discount, int discountOrdinal, CyclePlan cycle) {
            return charge(InvoiceLine.Type.PLAN_FEE, plan.price());
        }

        @Override
        public PricedCharge upgradeDifference(PlanVersion current, PlanVersion target, DiscountPolicy discount,
                int discountOrdinal, CyclePlan cycle, LocalDate from) {
            Money difference = target.price().minus(current.price());
            if (!difference.positive()) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "업그레이드가 아니다");
            }
            return charge(InvoiceLine.Type.UPGRADE_DIFFERENCE, difference);
        }

        private static PricedCharge charge(InvoiceLine.Type type, Money amount) {
            return new PricedCharge(amount, List.of(new InvoiceLine(type, amount, null, null, type.name())),
                    Map.of("fake", true));
        }
    }

    /** 테스트가 넣은 회차와 문서를 돌려준다. */
    public static final class FakeBillingQueries implements BillingQueries, Resettable {

        private final List<BillingCycle> cycles = new CopyOnWriteArrayList<>();
        private final List<Invoice> invoices = new CopyOnWriteArrayList<>();

        public void add(BillingCycle cycle) {
            cycles.add(cycle);
        }

        public void add(Invoice invoice) {
            invoices.add(invoice);
        }

        @Override
        public BillingCycle cycle(CycleId id) {
            return cycles.stream().filter(cycle -> cycle.id().equals(id)).findFirst().orElseThrow(FakePorts::notFound);
        }

        @Override
        public Optional<BillingCycle> finalizedCycleOn(SubscriptionId subscriptionId, LocalDate date) {
            return cyclesOf(subscriptionId).stream()
                    .filter(cycle -> cycle.finalized() && cycle.plan().period().contains(date)).findFirst();
        }

        @Override
        public List<BillingCycle> cyclesOf(SubscriptionId subscriptionId) {
            return cycles.stream().filter(cycle -> cycle.subscriptionId().equals(subscriptionId)).toList();
        }

        @Override
        public int countDiscountedCycles(SubscriptionId subscriptionId, PolicyVersionId discountPolicyId) {
            return (int) cyclesOf(subscriptionId).stream().filter(cycle -> cycle.discountOrdinal() != null).count();
        }

        @Override
        public Invoice invoice(InvoiceId id) {
            return invoices.stream().filter(invoice -> invoice.id().equals(id)).findFirst().orElseThrow(FakePorts::notFound);
        }

        @Override
        public List<Invoice> invoicesOf(CycleId cycleId) {
            return invoices.stream().filter(invoice -> invoice.cycleId().equals(cycleId)).toList();
        }

        @Override
        public Optional<Invoice> effectiveInvoice(CycleId cycleId) {
            List<Invoice> all = invoicesOf(cycleId);
            return all.stream()
                    .filter(invoice -> invoice.kind() == Invoice.Kind.ORIGINAL || invoice.kind() == Invoice.Kind.REPLACEMENT)
                    .filter(invoice -> all.stream().noneMatch(other -> invoice.id().equals(other.voidsId())))
                    .findFirst();
        }

        @Override
        public void reset() {
            cycles.clear();
            invoices.clear();
        }
    }

    /** 예약한 날짜와 중단 사유를 기억한다. */
    public static final class FakeCollectionSchedule implements CollectionSchedule, Resettable {

        private final Map<ReceivableId, LocalDate> dates = new ConcurrentHashMap<>();
        private final Map<ReceivableId, String> stopped = new ConcurrentHashMap<>();

        public Map<ReceivableId, LocalDate> dates() {
            return Map.copyOf(dates);
        }

        public Map<ReceivableId, String> stopped() {
            return Map.copyOf(stopped);
        }

        @Override
        public void open(OperationContext context, ReceivableId receivableId, CustomerId customerId,
                PolicyVersionId dunningPolicyId, LocalDate collectionDate) {
            dates.put(receivableId, collectionDate);
        }

        /** 회수가 끝났는지와 남은 횟수는 모른다. 중단된 채권만 빼고 날짜를 바꾼다. */
        @Override
        public void reopen(OperationContext context, ReceivableId receivableId, CustomerId customerId,
                PolicyVersionId dunningPolicyId, LocalDate collectionDate) {
            if (!stopped.containsKey(receivableId)) {
                dates.put(receivableId, collectionDate);
            }
        }

        @Override
        public void moveTo(OperationContext context, ReceivableId receivableId, LocalDate collectionDate) {
            dates.put(receivableId, collectionDate);
        }

        @Override
        public void stop(OperationContext context, ReceivableId receivableId, String reason) {
            stopped.put(receivableId, reason);
        }

        @Override
        public void reset() {
            dates.clear();
            stopped.clear();
        }
    }

    /** 등록된 차이 건을 기억한다. */
    public static final class FakeReconciliationCases implements ReconciliationCases, Resettable {

        public record Opened(CaseId id, Set<DifferenceCategory> categories, String internalType, UUID internalId,
                Money amountDifference, String detail) {
        }

        private final List<Opened> opened = new CopyOnWriteArrayList<>();

        public List<Opened> opened() {
            return new ArrayList<>(opened);
        }

        @Override
        public CaseId open(OperationContext context, Set<DifferenceCategory> categories, String internalType,
                UUID internalId, Money amountDifference, String detail) {
            var id = CaseId.newId();
            opened.add(new Opened(id, Set.copyOf(categories), internalType, internalId, amountDifference, detail));
            return id;
        }

        @Override
        public void reset() {
            opened.clear();
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, "찾을 수 없다");
    }
}
