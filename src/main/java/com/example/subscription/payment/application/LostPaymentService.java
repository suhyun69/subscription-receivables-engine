package com.example.subscription.payment.application;

import java.util.regex.Pattern;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;

/**
 * 백업에서 복원해 사라진 카드 결제의 등록(Q48). 담당자가 적은 금액이나 거래 번호는 받지 않고 결제사가 승인했다고 답한
 * 것만 등록한다. 돈을 새로 요청하지 않으므로 결제 요청이 막혀 있어도 할 수 있다.
 */
@Service
public class LostPaymentService {

    /** 순번은 int에 들어가는 아홉 자리까지만 받는다. */
    private static final Pattern ATTEMPT_NO = Pattern.compile("[1-9][0-9]{0,8}");

    /**
     * @param created   거짓이면 이미 수납에 반영돼 있어 아무것도 바꾸지 않았다
     * @param remaining 지금 채권에 남은 금액
     */
    public record RegisteredPayment(boolean created, AttemptId attemptId, ReceiptId receiptId, Money amount, Money remaining) {
    }

    private final PaymentStore store;
    private final PaymentTransactions transactions;
    private final PaymentProvider provider;
    private final ReceivableQueries receivables;

    LostPaymentService(PaymentStore store, PaymentTransactions transactions, PaymentProvider provider,
            ReceivableQueries receivables) {
        this.store = store;
        this.transactions = transactions;
        this.provider = provider;
        this.receivables = receivables;
    }

    /** @param paymentRequestKey 결제사에 보낸 결제 요청 번호. 그 채권의 번호로 시작해야 한다 */
    public RegisteredPayment register(ReceivableId id, String paymentRequestKey, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        int attemptNo = attemptNo(id, paymentRequestKey);
        // 없는 채권이면 결제사에 묻지 않는다.
        store.collectionCase(id);
        Result.Succeeded confirmed = switch (PaymentProcessor.ask(() -> provider.findCharge(paymentRequestKey))) {
            case Result.Succeeded succeeded -> succeeded;
            case Result.Declined declined ->
                    throw new BusinessException(ErrorCode.INVALID_STATE, "결제사가 승인하지 않은 결제다");
            case Result.NotReceived notReceived ->
                    throw new BusinessException(ErrorCode.INVALID_STATE, "결제사가 받은 적이 없는 결제다");
            case Result.Unknown unknown ->
                    throw new BusinessException(ErrorCode.RESULT_PENDING, "결제사에서 결과를 확인하지 못했다. 나중에 다시 해야 한다");
        };
        boolean created = transactions.registerLost(id, attemptNo, confirmed, reason, requestKey, actor);
        PaymentAttempt attempt = store.findAttempt(provider.code(), paymentRequestKey).orElseThrow();
        return new RegisteredPayment(created, attempt.id(), attempt.receiptId(), confirmed.amount(), receivables.get(id).balance());
    }

    private static int attemptNo(ReceivableId id, String paymentRequestKey) {
        String prefix = id + "-";
        if (paymentRequestKey != null && paymentRequestKey.startsWith(prefix)) {
            String number = paymentRequestKey.substring(prefix.length());
            if (ATTEMPT_NO.matcher(number).matches()) {
                return Integer.parseInt(number);
            }
        }
        throw new BusinessException(ErrorCode.INVALID_REQUEST, "결제 요청 번호가 이 채권의 것이 아니다");
    }
}
