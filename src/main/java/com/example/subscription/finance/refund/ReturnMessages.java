package com.example.subscription.finance.refund;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.integration.application.port.InboxHandler;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 결제사가 알려 온 환불 결과, 차지백, 강제 취소. 형식은 가짜 결제사의 것이고 실제 결제사를 붙일 때 다시 정한다.
 * 결제({@code PAYMENT})는 payment가 맡는다.
 */
@Component
class ReturnMessages implements InboxHandler {

    private static final Set<String> TYPES = Set.of("REFUND", "CHARGEBACK", "CANCELLATION");

    private final PaymentProvider provider;
    private final RefundStore refunds;
    private final RefundProcessor processor;
    private final ForcedReturns forcedReturns;
    private final ReceiptQueries receipts;

    ReturnMessages(PaymentProvider provider, RefundStore refunds, RefundProcessor processor, ForcedReturns forcedReturns,
            ReceiptQueries receipts) {
        this.provider = provider;
        this.refunds = refunds;
        this.processor = processor;
        this.forcedReturns = forcedReturns;
        this.receipts = receipts;
    }

    @Override
    public boolean supports(InboxMessage message) {
        return message.source().equals(provider.code()) && TYPES.contains(text(message.payload(), "type"));
    }

    @Override
    public Outcome handle(InboxMessage message) {
        String type = text(message.payload(), "type");
        return type.equals("REFUND") ? refund(message.payload()) : forcedReturn(ReturnKind.valueOf(type), message.payload());
    }

    /** 메시지의 결과를 믿지 않고 요청 번호로 다시 조회한다. */
    private Outcome refund(JsonNode payload) {
        Refund refund = refunds.findByRequestKey(provider.code(), text(payload, "requestKey")).orElse(null);
        if (refund == null) {
            return Outcome.NEEDS_REVIEW;
        }
        Result result = provider.findRefund(refund.requestKey());
        if (result instanceof Result.Unknown) {
            throw new BusinessException(ErrorCode.RESULT_PENDING, "아직 결과를 확인할 수 없는 환불이다");
        }
        boolean contradictsSuccess = refund.status() == RefundStatus.SUCCEEDED && result instanceof Result.Declined;
        if (contradictsSuccess || result instanceof Result.NotReceived) {
            return Outcome.NEEDS_REVIEW;
        }
        processor.apply(refund, result);
        return Outcome.PROCESSED;
    }

    /** 내부 금액과 맞지 않으면 차이 건이 담당자의 할 일이 되므로 메시지는 처리한 것으로 본다. */
    private Outcome forcedReturn(ReturnKind kind, JsonNode payload) {
        String txnId = text(payload, "txnId");
        JsonNode amount = payload.path("amountMinor");
        Instant occurredAt = instant(text(payload, "occurredAt"));
        if (txnId.isBlank() || occurredAt == null || !amount.isIntegralNumber() || !amount.canConvertToLong()
                || amount.longValue() <= 0) {
            return Outcome.NEEDS_REVIEW;
        }
        var receipt = receipts.findByTransaction(provider.code(), provider.merchantId(), text(payload, "originalTxnId"));
        if (receipt.isEmpty()) {
            return Outcome.NEEDS_REVIEW;
        }
        forcedReturns.reflect(receipt.get().id(), kind, Money.won(amount.longValue()), provider.code(), txnId, occurredAt);
        return Outcome.PROCESSED;
    }

    private static String text(JsonNode payload, String name) {
        return payload.path(name).asString("");
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
