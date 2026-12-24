package com.example.subscription.receivables.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import com.example.subscription.receivables.application.port.Movement;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 채권 하나의 기준일 잔액과 거래 내역(R08-01~03). 목록과 합계는 reporting이 맡는다.
 *
 * <p>{@code asOfDate}는 귀속일의 끝(없으면 오늘), {@code knownAt}은 저장 시각의 끝(없으면 지금)이다.
 */
@RestController
@RequestMapping("/admin/receivables/{id}")
class ReceivableController {

    private final DatabaseReceivableQueries queries;
    private final CurrentActor currentActor;
    private final BusinessTime time;

    ReceivableController(DatabaseReceivableQueries queries, CurrentActor currentActor, BusinessTime time) {
        this.queries = queries;
        this.currentActor = currentActor;
        this.time = time;
    }

    record BalanceView(UUID receivableId, LocalDate asOfDate, Instant knownAt, long original, long added, long reduced,
            long allocated, long writtenOff, long balance) {
    }

    @GetMapping("/balance")
    BalanceView balance(@PathVariable UUID id, @RequestParam(required = false) LocalDate asOfDate,
            @RequestParam(required = false) Instant knownAt) {
        requireReader();
        LocalDate date = asOfDate == null ? time.today() : asOfDate;
        Instant known = knownAt == null ? time.now() : knownAt;
        var amounts = queries.breakdownAsOf(new ReceivableId(id), date, known);
        return new BalanceView(id, date, known, amounts.original().amount(), amounts.added().amount(),
                amounts.reduced().amount(), amounts.allocated().amount(), amounts.writtenOff().amount(),
                amounts.balance().amount());
    }

    @GetMapping("/movements")
    List<Movement> movements(@PathVariable UUID id, @RequestParam(required = false) LocalDate asOfDate,
            @RequestParam(required = false) Instant knownAt) {
        requireReader();
        LocalDate date = asOfDate == null ? time.today() : asOfDate;
        Instant known = knownAt == null ? time.now() : knownAt;
        var receivable = queries.get(new ReceivableId(id));
        return queries.movements(receivable.id()).stream()
                .filter(movement -> !movement.postingDate().isAfter(date) && !movement.recordedAt().isAfter(known))
                .toList();
    }

    private void requireReader() {
        currentActor.get().requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR, Role.APPROVER, Role.SUPPORT_READONLY);
    }
}
