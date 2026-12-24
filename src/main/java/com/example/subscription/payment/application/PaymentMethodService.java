package com.example.subscription.payment.application;

import java.time.LocalDate;
import java.util.Optional;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PaymentMethodId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.PaymentMethod;
import org.springframework.stereotype.Service;

/** 고객의 결제수단. 결제사가 준 토큰만 저장하고 카드번호는 받지 않는다. */
@Service
public class PaymentMethodService {

    private final Operations operations;
    private final PaymentStore store;
    private final CollectionRules rules;
    private final PaymentProvider provider;

    PaymentMethodService(Operations operations, PaymentStore store, CollectionRules rules, PaymentProvider provider) {
        this.operations = operations;
        this.store = store;
        this.rules = rules;
        this.provider = provider;
    }

    /**
     * 결제수단을 등록하거나 바꾼다. 수단이 없어 멈춘 회수는 남은 횟수 안에서 다음 예정일에 결제한다(Q06).
     * 횟수는 다시 세지 않는다(R04-02).
     *
     * @param token         결제사가 준 토큰
     * @param maskedDisplay 화면에 보일 이름. 예: {@code 국민 **** 1234}
     */
    @TlaAction("R04.ChangeCard")
    public PaymentMethod change(String providerCode, String token, String maskedDisplay, String requestKey, Actor actor) {
        CustomerId customer = customerOf(actor);
        if (!provider.code().equals(providerCode)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "쓸 수 없는 결제사다");
        }
        // 잘못 만든 화면이 카드번호를 보내도 저장하지 않는다.
        if (token == null || token.isBlank() || maskedDisplay == null || maskedDisplay.isBlank()
                || looksLikeCardNumber(token) || digits(maskedDisplay).length() > 10) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "결제사가 준 토큰과 가린 번호만 등록할 수 있다");
        }
        record Request(String provider, String token, String maskedDisplay) {
        }
        // 요청 내용은 해시로만 저장된다. 결과, 이력, 이벤트에는 토큰을 넣지 않는다.
        var command = new OperationCommand(OperationType.CHANGE_PAYMENT_METHOD, requestKey,
                new Request(providerCode, token, maskedDisplay), actor, customer, null, null);
        return operations.execute(command, PaymentMethod.class, context -> {
            var method = new PaymentMethod(PaymentMethodId.newId(), customer, providerCode, maskedDisplay, context.recordedAt());
            store.replaceMethod(context, method, token);
            store.casesNeedingMethod(customer).forEach(collection -> resume(context, collection));
            return method;
        });
    }

    private void resume(OperationContext context, CollectionCase waiting) {
        // 이용정지 작업보다 먼저 수단을 바꿔도 마지막 재시도일은 이미 지났다.
        CollectionCase collection = rules.suspendIfMethodWaitOver(context, waiting);
        var next = collection.upcomingSlot(rules.retryAfterDays(collection), rules.lastSentOn(collection.receivableId()),
                context.today());
        store.save(context, "COLLECTION_RESUMED", collection,
                next.map((LocalDate date) -> collection.waitingFor(date)).orElseGet(collection::exhausted));
    }

    public Optional<PaymentMethod> current(Actor actor) {
        return store.activeMethod(customerOf(actor));
    }

    private static CustomerId customerOf(Actor actor) {
        actor.requireAny(Role.CUSTOMER);
        return actor.customerId();
    }

    private static boolean looksLikeCardNumber(String token) {
        String digits = token.replaceAll("[\\s-]", "");
        if (!digits.matches("[0-9]{13,19}")) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            int weighted = i % 2 == 0 ? digit : digit * 2;
            sum += weighted > 9 ? weighted - 9 : weighted;
        }
        return sum % 10 == 0;
    }

    private static String digits(String text) {
        return text.replaceAll("[^0-9]", "");
    }
}
