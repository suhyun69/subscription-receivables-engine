package com.example.subscription.receivables.closing;

import java.time.YearMonth;
import java.util.List;

import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import com.example.subscription.receivables.closing.PeriodClosing.ClosedPeriod;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 월 마감과 마감 내역(Q24). */
@RestController
@RequestMapping("/admin/close-periods")
class PeriodClosingController {

    private final PeriodClosing closing;
    private final CurrentActor currentActor;

    PeriodClosingController(PeriodClosing closing, CurrentActor currentActor) {
        this.closing = closing;
        this.currentActor = currentActor;
    }

    /** @param month {@code 2026-02} 형식 */
    record CloseRequest(YearMonth month, String reason) {
    }

    @PostMapping
    ClosedPeriod close(@RequestHeader("Idempotency-Key") String key, @RequestBody CloseRequest body) {
        return closing.close(body.month(), body.reason(), key, currentActor.get());
    }

    @GetMapping
    List<ClosedPeriod> list() {
        currentActor.get().requireAny(Role.FINANCE_OPERATOR, Role.APPROVER);
        return closing.closedPeriods();
    }
}
