package com.example.subscription.reconciliation.adapter.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.reconciliation.application.ExternalTransaction;
import com.example.subscription.reconciliation.application.ExternalTransactionService;
import com.example.subscription.reconciliation.application.ExternalTransactionService.Details;
import com.example.subscription.reconciliation.application.ReconciliationCase;
import com.example.subscription.reconciliation.application.ReconciliationCaseService;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 외부 거래 등록·비교와 차이 건 관리(R09-01~04). */
@RestController
@RequestMapping("/admin")
class ReconciliationController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final ExternalTransactionService transactions;
    private final ReconciliationCaseService cases;
    private final CurrentActor currentActor;

    ReconciliationController(ExternalTransactionService transactions, ReconciliationCaseService cases,
            CurrentActor currentActor) {
        this.transactions = transactions;
        this.cases = cases;
        this.currentActor = currentActor;
    }

    record Registration(String source, String account, String externalTxnId, @NotNull ExternalTransaction.Type type,
            @NotNull Long amount, @NotNull Instant occurredAt, String reason) {
    }

    record Assignment(String owner, String reason) {
    }

    record Investigation(List<DifferenceCategory> categories, String cause, String resolution, String reason) {
    }

    record Closing(String cause, String resolution, String reason) {
    }

    @PostMapping("/external-transactions")
    Details register(@RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Registration body) {
        var actor = currentActor.get();
        var transaction = new ExternalTransaction.NewTransaction(body.source(), body.account(), body.externalTxnId(),
                body.type(), Money.won(body.amount()), body.occurredAt());
        return transactions.details(transactions.register(transaction, body.reason(), key, actor).id(), actor);
    }

    @GetMapping("/external-transactions/{id}")
    Details transaction(@PathVariable UUID id) {
        return transactions.details(id, currentActor.get());
    }

    /** 등록했지만 비교하지 못한 거래. */
    @GetMapping("/external-transactions/uncompared")
    List<ExternalTransaction> uncompared() {
        return transactions.uncompared(currentActor.get());
    }

    /** 상태를 적지 않으면 끝나지 않은 차이를 돌려준다. */
    @GetMapping("/reconciliation-cases")
    List<ReconciliationCase> list(@RequestParam(required = false) ReconciliationCase.Status status,
            @RequestParam(required = false) String owner, @RequestParam(required = false) UUID after) {
        return cases.list(status, owner, after == null ? null : new CaseId(after), currentActor.get());
    }

    @GetMapping("/reconciliation-cases/{id}")
    ReconciliationCase get(@PathVariable UUID id) {
        return cases.get(new CaseId(id), currentActor.get());
    }

    @PostMapping("/reconciliation-cases/{id}/assign")
    ReconciliationCase assign(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Assignment body) {
        return cases.assign(new CaseId(id), body.owner(), body.reason(), key, currentActor.get());
    }

    @PostMapping("/reconciliation-cases/{id}/investigate")
    ReconciliationCase investigate(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody Investigation body) {
        return cases.investigate(new CaseId(id), body.categories(), body.cause(), body.resolution(), body.reason(), key,
                currentActor.get());
    }

    @PostMapping("/reconciliation-cases/{id}/close")
    ReconciliationCase close(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Closing body) {
        return cases.close(new CaseId(id), body.cause(), body.resolution(), body.reason(), key, currentActor.get());
    }
}
