package com.example.subscription.billing.application;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.example.subscription.billing.application.port.CycleCalculator;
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
import com.example.subscription.common.ServicePeriod;
import org.springframework.stereotype.Component;

/** 날짜와 금액의 계산. 시각도 DB도 읽지 않는다. */
@Component
class StandardCycleCalculator implements CycleCalculator {

    /** 계산 방식을 바꾸면 올린다. 산정 근거와 함께 저장한다. */
    static final String ALGORITHM_VERSION = "1";

    @Override
    public CyclePlan plan(int cycleNumber, LocalDate serviceStart, int anchorDay, BillingPolicy policy) {
        if (cycleNumber < 1 || anchorDay < 1 || anchorDay > 31) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "회차 번호나 청구 기준일이 범위를 벗어났다");
        }
        LocalDate end = nextBoundary(serviceStart, anchorDay);
        var period = new ServicePeriod(serviceStart, end);
        // 끝이 언제나 기준일이므로, 기준일로 본 한 달은 한 달 앞의 기준일에서 시작한다.
        var reference = new ServicePeriod(anchorDate(YearMonth.from(end).minusMonths(1), anchorDay), end);
        return new CyclePlan(cycleNumber, period, reference, !period.equals(reference), serviceStart,
                serviceStart.plusDays(policy.dueAfterDays()), serviceStart);
    }

    /** 직전 시작일의 날짜가 아니라 계약의 기준일로 정한다. 그래야 2월 28일 다음이 3월 31일이 된다. */
    private static LocalDate nextBoundary(LocalDate start, int anchorDay) {
        YearMonth month = YearMonth.from(start);
        LocalDate sameMonth = anchorDate(month, anchorDay);
        return sameMonth.isAfter(start) ? sameMonth : anchorDate(month.plusMonths(1), anchorDay);
    }

    private static LocalDate anchorDate(YearMonth month, int anchorDay) {
        return month.atDay(Math.min(anchorDay, month.lengthOfMonth()));
    }

    @Override
    public PricedCharge price(PlanVersion plan, DiscountPolicy discount, int discountOrdinal, CyclePlan cycle) {
        List<InvoiceLine> lines = new ArrayList<>(monthlyLines(plan, discount, discountOrdinal));
        if (cycle.stub()) {
            Money net = sum(lines);
            long days = cycle.period().days();
            long month = cycle.reference().days();
            // 할인까지 뺀 순요금을 한 번만 일할 계산하고, 줄어든 만큼을 항목 하나로 보인다.
            lines.add(proratedLine(Type.ADJUSTMENT, net.multiplyRoundHalfUp(days, month).minus(net), days, month,
                    "일할 계산: 순요금 %d원 × %d/%d일".formatted(net.amount(), days, month)));
        }
        var input = basis(discount, discountOrdinal, cycle);
        putPlan(input, "plan", plan);
        return new PricedCharge(sum(lines), lines, input);
    }

    @Override
    public PricedCharge upgradeDifference(PlanVersion current, PlanVersion target, DiscountPolicy discount,
            int discountOrdinal, CyclePlan cycle, LocalDate from) {
        if (!cycle.period().contains(from)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "적용일이 회차의 이용기간 밖이다: " + from);
        }
        long days = ChronoUnit.DAYS.between(from, cycle.period().end());
        long month = cycle.reference().days();
        Money currentNet = sum(monthlyLines(current, discount, discountOrdinal));
        Money targetNet = sum(monthlyLines(target, discount, discountOrdinal));
        List<InvoiceLine> lines = List.of(
                proratedLine(Type.UPGRADE_DIFFERENCE, currentNet.multiplyRoundHalfUp(days, month).negate(), days, month,
                        "기존 요금제의 남은 기간: 순요금 %d원 × %d/%d일".formatted(currentNet.amount(), days, month)),
                proratedLine(Type.UPGRADE_DIFFERENCE, targetNet.multiplyRoundHalfUp(days, month), days, month,
                        "새 요금제의 남은 기간: 순요금 %d원 × %d/%d일".formatted(targetNet.amount(), days, month)));
        Money difference = sum(lines);
        if (!difference.positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "추가로 청구할 차액이 없어 바로 바꿀 수 없다");
        }
        var input = basis(discount, discountOrdinal, cycle);
        putPlan(input, "currentPlan", current);
        putPlan(input, "targetPlan", target);
        input.put("from", from.toString());
        return new PricedCharge(difference, lines, input);
    }

    /** 한 달 요금과 할인. 정률을 먼저, 정액을 나중에 빼고 남은 금액보다 많이 빼지 않는다(Q17). */
    private static List<InvoiceLine> monthlyLines(PlanVersion plan, DiscountPolicy discount, int ordinal) {
        List<InvoiceLine> lines = new ArrayList<>();
        Money net = plan.price();
        lines.add(line(Type.PLAN_FEE, net, "월 이용료"));
        if (discount == null) {
            return lines;
        }
        if (ordinal < 1) {
            throw new IllegalArgumentException("할인 회차는 1부터 센다: " + ordinal);
        }
        if (discount.cycles() != null && ordinal > discount.cycles()) {
            return lines;
        }
        if (discount.percent() > 0) {
            Money cut = net.multiplyRoundHalfUp(discount.percent(), 100).min(net);
            lines.add(line(Type.PERCENT_DISCOUNT, cut.negate(), "정률 할인 " + discount.percent() + "%"));
            net = net.minus(cut);
        }
        if (discount.fixedAmount().positive()) {
            Money cut = discount.fixedAmount().min(net);
            lines.add(line(Type.FIXED_DISCOUNT, cut.negate(), "정액 할인 " + discount.fixedAmount().amount() + "원"));
        }
        return lines;
    }

    private static InvoiceLine line(Type type, Money amount, String description) {
        return new InvoiceLine(type, amount, null, null, description);
    }

    private static InvoiceLine proratedLine(Type type, Money amount, long days, long month, String description) {
        return new InvoiceLine(type, amount, Math.toIntExact(days), Math.toIntExact(month), description);
    }

    private static Money sum(List<InvoiceLine> lines) {
        return lines.stream().map(InvoiceLine::amount).reduce(Money.ZERO, Money::plus);
    }

    private static Map<String, Object> basis(DiscountPolicy discount, int ordinal, CyclePlan cycle) {
        Map<String, Object> input = new TreeMap<>();
        input.put("cycleNumber", cycle.cycleNumber());
        input.put("stub", cycle.stub());
        input.put("serviceStart", cycle.period().start().toString());
        input.put("serviceEnd", cycle.period().end().toString());
        input.put("referenceStart", cycle.reference().start().toString());
        input.put("referenceEnd", cycle.reference().end().toString());
        if (discount != null) {
            input.put("discountPercent", discount.percent());
            input.put("discountFixedAmount", discount.fixedAmount().amount());
            input.put("discountOrdinal", ordinal);
            if (discount.cycles() != null) {
                input.put("discountCycles", discount.cycles());
            }
        }
        return input;
    }

    private static void putPlan(Map<String, Object> input, String name, PlanVersion plan) {
        input.put(name + "VersionId", plan.id().value().toString());
        input.put(name + "Price", plan.price().amount());
    }
}
