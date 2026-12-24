package com.example.subscription.finance.settlement;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.finance.settlement.AllocationSuggestions.Suggestion;
import com.example.subscription.finance.settlement.SettlementService.Deposited;
import com.example.subscription.finance.settlement.SettlementService.Line;
import com.example.subscription.finance.settlement.SettlementService.ReceiptState;
import com.example.subscription.receivables.application.port.Receivable;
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

/** 충당, 충당 취소, 이의 제기 표시. 충당 없이 수납만 등록하는 것은 collections가 맡는다. */
@RestController
@RequestMapping("/admin")
class SettlementController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final SettlementService settlement;
    private final AllocationSuggestions suggestions;
    private final DisputeService disputes;
    private final CurrentActor currentActor;

    SettlementController(SettlementService settlement, AllocationSuggestions suggestions, DisputeService disputes,
            CurrentActor currentActor) {
        this.settlement = settlement;
        this.suggestions = suggestions;
        this.disputes = disputes;
        this.currentActor = currentActor;
    }

    /**
     * @param source        은행 코드
     * @param receivableIds 충당할 채권. 적은 순서대로 남은 잔액까지 충당한다
     */
    record Deposit(@NotNull UUID customerId, @NotNull NewReceipt.Method method, String source, String sourceAccount,
            String externalTxnId, String payerName, String proofRef, @NotNull Instant receivedAt, @NotNull Long amount,
            @NotNull List<@NotNull UUID> receivableIds, String reason) {

        NewReceipt receipt() {
            return new NewReceipt(new CustomerId(customerId), method, source, sourceAccount, externalTxnId, payerName, proofRef,
                    receivedAt, Money.won(amount));
        }
    }

    record Target(@NotNull UUID receivableId, @NotNull Long amount) {
    }

    record Allocate(@NotNull List<@NotNull @Valid Target> allocations, String reason) {
    }

    /** @param amount 비우면 남은 금액 전부 */
    record Reverse(Long amount, String reason) {
    }

    record Reason(String reason) {
    }

    /** 채권이 정해진 입금을 수납하면서 바로 충당한다. */
    @PostMapping("/deposits")
    Deposited deposit(@RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Deposit body) {
        return settlement.deposit(body.receipt(), body.receivableIds().stream().map(ReceivableId::new).toList(), body.reason(),
                key, currentActor.get());
    }

    /** @param exclude 뺄 채권 */
    @GetMapping("/receipts/{id}/allocation-suggestion")
    Suggestion suggest(@PathVariable UUID id, @RequestParam(defaultValue = "") Set<UUID> exclude) {
        return suggestions.suggest(new ReceiptId(id), exclude.stream().map(ReceivableId::new).collect(Collectors.toSet()),
                currentActor.get());
    }

    @PostMapping("/receipts/{id}/allocations")
    ReceiptState allocate(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Allocate body) {
        var lines = body.allocations().stream()
                .map(target -> new Line(new ReceivableId(target.receivableId()), Money.won(target.amount()))).toList();
        return settlement.allocate(new ReceiptId(id), lines, body.reason(), key, currentActor.get());
    }

    @PostMapping("/allocations/{id}/reverse")
    ReceiptState reverse(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reverse body) {
        return settlement.reverse(new AllocationId(id), body.amount() == null ? null : Money.won(body.amount()), body.reason(),
                key, currentActor.get());
    }

    @PostMapping("/receivables/{id}/dispute")
    Receivable dispute(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return disputes.setDisputed(new ReceivableId(id), true, body.reason(), key, currentActor.get());
    }

    @PostMapping("/receivables/{id}/dispute/resolve")
    Receivable resolveDispute(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return disputes.setDisputed(new ReceivableId(id), false, body.reason(), key, currentActor.get());
    }
}
