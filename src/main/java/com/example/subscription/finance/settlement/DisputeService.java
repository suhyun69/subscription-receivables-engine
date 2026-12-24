package com.example.subscription.finance.settlement;

import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;

/** 채권의 이의 제기 표시와 해제(Q20). 금액은 바꾸지 않는다. 처리자와 사유는 채권 원장의 변경 이력에 남는다. */
@Service
class DisputeService {

    private final Operations operations;
    private final ReceivableLedger ledger;
    private final ReceivableQueries receivables;

    DisputeService(Operations operations, ReceivableLedger ledger, ReceivableQueries receivables) {
        this.operations = operations;
        this.ledger = ledger;
        this.receivables = receivables;
    }

    Receivable setDisputed(ReceivableId id, boolean disputed, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        SettlementService.requireReason(reason);
        record Request(ReceivableId receivableId, boolean disputed) {
        }
        var command = new OperationCommand(OperationType.SET_DISPUTE, requestKey, new Request(id, disputed), actor,
                receivables.get(id).customerId(), null, reason);
        return operations.execute(command, Receivable.class, context -> {
            ledger.setDisputed(context, id, disputed);
            return receivables.get(id);
        });
    }
}
