package com.example.subscription.billing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Random;

import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.InvoiceLine.Type;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.tla.TlaInvariant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class StandardCycleCalculatorTest {

    private static final BillingPolicy POLICY = new BillingPolicy(7);

    private final StandardCycleCalculator calculator = new StandardCycleCalculator();

    @ParameterizedTest
    @CsvSource({"2027, 2027-02-28", "2028, 2028-02-29"})
    @TlaInvariant("R02.R02_02_BoundaryFollowsAnchor")
    void R02_02_UAT_01_1월_31일_가입의_다음_청구일은_2월_말일과_3월_31일이다(int year, LocalDate february) {
        CyclePlan first = calculator.plan(1, LocalDate.of(year, 1, 31), 31, POLICY);
        CyclePlan second = calculator.plan(2, first.period().end(), 31, POLICY);

        assertThat(second.billingDate()).isEqualTo(february);
        assertThat(second.period().end()).isEqualTo(LocalDate.of(year, 3, 31));
        assertThat(first.stub() || second.stub()).isFalse();
    }

    @Test
    @TlaInvariant("R02.R02_02_BoundaryFollowsAnchor")
    void R02_02_모든_기준일에서_회차가_빈틈없이_이어지고_끝은_기준일이다() {
        for (int anchor = 1; anchor <= 31; anchor++) {
            LocalDate start = YearMonth.of(2027, 1).atDay(anchor);
            // 윤년인 2028년과 평년인 2100년의 2월을 모두 지난다.
            for (int number = 1; number <= 12 * 75; number++) {
                CyclePlan plan = calculator.plan(number, start, anchor, POLICY);
                LocalDate end = plan.period().end();
                assertThat(plan.period().start()).isEqualTo(start);
                assertThat(end.getDayOfMonth()).isEqualTo(Math.min(anchor, end.lengthOfMonth()));
                assertThat(YearMonth.from(end)).isEqualTo(YearMonth.from(start).plusMonths(1));
                assertThat(plan.stub()).isFalse();
                assertThat(plan.reference()).isEqualTo(plan.period());
                start = end;
            }
        }
    }

    @Test
    @TlaInvariant("R02.R02_02_BoundaryFollowsAnchor")
    void R02_02_어느_날에_기준일을_바꿔도_보정_회차_뒤로_새_기준일을_따른다() {
        for (LocalDate start = LocalDate.of(2027, 1, 1); start.getYear() < 2029; start = start.plusDays(1)) {
            for (int anchor = 1; anchor <= 31; anchor++) {
                CyclePlan plan = calculator.plan(2, start, anchor, POLICY);
                LocalDate end = plan.period().end();
                assertThat(end).isAfter(start);
                assertThat(end.getDayOfMonth()).isEqualTo(Math.min(anchor, end.lengthOfMonth()));
                assertThat(plan.reference().end()).isEqualTo(end);
                assertThat(plan.reference().days()).isBetween(28L, 31L);
                assertThat(plan.period().days()).isLessThanOrEqualTo(plan.reference().days());
                assertThat(plan.stub()).isEqualTo(plan.period().days() < plan.reference().days());
                assertThat(calculator.plan(3, end, anchor, POLICY).stub()).isFalse();
            }
        }
    }

    @Test
    void R02_04_기준일을_15일로_바꾸면_보정_회차_15일을_28일로_나눈다() {
        CyclePlan stub = calculator.plan(2, LocalDate.of(2027, 2, 28), 15, POLICY);
        assertThat(stub.stub()).isTrue();
        assertThat(stub.period().end()).isEqualTo("2027-03-15");
        assertThat(stub.reference().start()).isEqualTo("2027-02-15");

        PricedCharge charge = calculator.price(plan(10_000), new DiscountPolicy(20, Money.won(1_000), null), 1, stub);

        // 7,000 × 15 ÷ 28 = 3,750
        assertThat(charge.total()).isEqualTo(Money.won(3_750));
        assertThat(charge.lines()).extracting(InvoiceLine::type, line -> line.amount().amount()).containsExactly(
                org.assertj.core.groups.Tuple.tuple(Type.PLAN_FEE, 10_000L),
                org.assertj.core.groups.Tuple.tuple(Type.PERCENT_DISCOUNT, -2_000L),
                org.assertj.core.groups.Tuple.tuple(Type.FIXED_DISCOUNT, -1_000L),
                org.assertj.core.groups.Tuple.tuple(Type.ADJUSTMENT, -3_250L));
        assertThat(charge.lines().getLast().quantityDays()).isEqualTo(15);
        assertThat(charge.lines().getLast().denominatorDays()).isEqualTo(28);
    }

    @Test
    void R02_04_UAT_04_30일_중_15일_남았을_때_올리면_차액은_2500원이다() {
        CyclePlan cycle = calculator.plan(1, LocalDate.of(2026, 4, 1), 1, POLICY);

        PricedCharge difference = calculator.upgradeDifference(plan(10_000), plan(15_000), null, 0, cycle,
                LocalDate.of(2026, 4, 16));

        assertThat(difference.total()).isEqualTo(Money.won(2_500));
        assertThat(difference.lines()).extracting(line -> line.amount().amount()).containsExactly(-5_000L, 7_500L);
        assertThat(difference.lines()).allSatisfy(line -> {
            assertThat(line.type()).isEqualTo(Type.UPGRADE_DIFFERENCE);
            assertThat(line.quantityDays()).isEqualTo(15);
            assertThat(line.denominatorDays()).isEqualTo(30);
        });
    }

    @ParameterizedTest
    @CsvSource({"2027-02-01, 28", "2028-02-01, 29", "2027-04-01, 30", "2027-03-01, 31"})
    void R02_04_일할_금액은_순요금에_남은_일수를_곱하고_그_달의_일수로_나눠_반올림한다(LocalDate start, int month) {
        CyclePlan cycle = calculator.plan(1, start, 1, POLICY);
        var discount = new DiscountPolicy(10, Money.won(333), null);
        for (int used = 0; used < month; used++) {
            int days = month - used;
            PricedCharge difference = calculator.upgradeDifference(plan(9_999), plan(17_777), discount, 1, cycle,
                    start.plusDays(used));
            // 9,999 - 1,000 - 333 = 8,666 / 17,777 - 1,778 - 333 = 15,666
            assertThat(difference.lines()).extracting(line -> line.amount().amount())
                    .containsExactly(-halfUp(8_666, days, month), halfUp(15_666, days, month));
        }
    }

    @Test
    void 차액이_없거나_더_싸거나_회차_밖의_날이면_바로_바꿀_수_없다() {
        CyclePlan cycle = calculator.plan(1, LocalDate.of(2026, 4, 1), 1, POLICY);
        LocalDate middle = LocalDate.of(2026, 4, 16);
        assertInvalid(() -> calculator.upgradeDifference(plan(10_000), plan(10_000), null, 0, cycle, middle));
        assertInvalid(() -> calculator.upgradeDifference(plan(10_000), plan(9_000), null, 0, cycle, middle));
        assertInvalid(() -> calculator.upgradeDifference(plan(1), plan(2), null, 0, cycle, cycle.period().end()));
        assertInvalid(() -> calculator.upgradeDifference(plan(1), plan(2), null, 0, cycle, LocalDate.of(2026, 3, 31)));
    }

    @Test
    void R02_06_UAT_05_정률_다음에_정액을_뺀다() {
        CyclePlan cycle = calculator.plan(1, LocalDate.of(2026, 3, 2), 2, POLICY);
        var discount = new DiscountPolicy(20, Money.won(1_000), 3);

        PricedCharge charge = calculator.price(plan(10_000), discount, 3, cycle);

        assertThat(charge.total()).isEqualTo(Money.won(7_000));
        assertThat(calculator.price(plan(10_000), discount, 4, cycle).total()).isEqualTo(Money.won(10_000));
    }

    @Test
    void R02_06_같은_입력이면_금액과_항목과_근거가_같다() {
        CyclePlan cycle = calculator.plan(1, LocalDate.of(2027, 2, 28), 15, POLICY);
        PlanVersion plan = plan(12_345);
        var discount = new DiscountPolicy(33, Money.won(777), 6);
        assertThat(new StandardCycleCalculator().price(plan, discount, 2, cycle))
                .isEqualTo(calculator.price(plan, discount, 2, cycle));
    }

    @Test
    @TlaInvariant("R02.R02_07_DiscountWithinBase")
    void R02_07_정액_할인이_요금보다_커도_0원까지만_뺀다() {
        CyclePlan cycle = calculator.plan(1, LocalDate.of(2026, 3, 2), 2, POLICY);
        // 명세의 잘못된 설계 nocap: 반값 할인 뒤에 남은 것보다 큰 정액을 뺀다.
        PricedCharge charge = calculator.price(plan(4), new DiscountPolicy(50, Money.won(3), null), 1, cycle);
        assertThat(charge.total()).isEqualTo(Money.ZERO);
        assertThat(charge.lines()).extracting(line -> line.amount().amount()).containsExactly(4L, -2L, -2L);
    }

    @Test
    @TlaInvariant("R02.R02_07_DiscountWithinBase")
    void R02_07_R02_08_무작위_할인에서도_0원_이상이고_항목의_합이_금액이다() {
        var random = new Random(20261224);
        for (int i = 0; i < 20_000; i++) {
            long price = random.nextLong(100_001);
            var discount = new DiscountPolicy(random.nextInt(101), Money.won(random.nextLong(120_000)), null);
            CyclePlan cycle = calculator.plan(2, LocalDate.of(2027, 1, 1).plusDays(random.nextInt(800)),
                    1 + random.nextInt(31), POLICY);

            PricedCharge charge = calculator.price(plan(price), discount, 1, cycle);

            long cut = -charge.lines().stream()
                    .filter(line -> List.of(Type.PERCENT_DISCOUNT, Type.FIXED_DISCOUNT).contains(line.type()))
                    .mapToLong(line -> line.amount().amount()).sum();
            assertThat(cut).isBetween(0L, price);
            assertThat(charge.lines().stream().mapToLong(line -> line.amount().amount()).sum())
                    .isEqualTo(charge.total().amount());
            assertThat(charge.total().amount())
                    .isEqualTo(halfUp(price - cut, cycle.period().days(), cycle.reference().days())).isNotNegative();
        }
    }

    @Test
    void 범위를_벗어난_기준일은_거부한다() {
        assertInvalid(() -> calculator.plan(1, LocalDate.of(2026, 3, 2), 0, POLICY));
        assertInvalid(() -> calculator.plan(1, LocalDate.of(2026, 3, 2), 32, POLICY));
    }

    private static long halfUp(long amount, long days, long month) {
        return BigDecimal.valueOf(amount * days).divide(BigDecimal.valueOf(month), 0, RoundingMode.HALF_UP).longValueExact();
    }

    private static PlanVersion plan(long price) {
        return new PlanVersion(PlanVersionId.newId(), PlanId.newId(), 1, Money.won(price),
                PlanVersion.Audience.ALL_SUBSCRIBERS, LocalDate.of(2020, 1, 1), true);
    }

    private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
}
