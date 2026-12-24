package com.example.subscription.billing.application.port;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;

/**
 * 확정된 청구 문서. 저장한 뒤에는 바뀌지 않는다(R07-01).
 *
 * @param rootId     회차의 원본
 * @param voidsId    취소 문서면 취소한 문서, 아니면 {@code null}
 * @param replacesId 대체 청구면 취소된 문서, 아니면 {@code null}
 * @param dueDate    갚아야 하는 문서가 아니면 {@code null}
 */
public record Invoice(InvoiceId id, CycleId cycleId, String documentNo, Kind kind, Money amount, LocalDate dueDate,
        InvoiceId rootId, InvoiceId voidsId, InvoiceId replacesId, String reason, LocalDate issuedOn,
        List<InvoiceLine> lines) {

    public enum Kind { ORIGINAL, DEBIT_NOTE, CREDIT_NOTE, VOID_NOTE, REPLACEMENT }
}
