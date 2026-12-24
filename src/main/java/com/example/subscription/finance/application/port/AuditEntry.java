package com.example.subscription.finance.application.port;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 변경 이력 한 건. 카드 토큰 같은 결제 정보는 넣지 않는다.
 *
 * @param before        바뀌기 전 값. 새로 생겼으면 {@code null}
 * @param after         바뀐 값
 * @param effectiveDate 적용일
 */
public record AuditEntry(String action, String entityType, UUID entityId, Object before, Object after,
        LocalDate effectiveDate) {
}
