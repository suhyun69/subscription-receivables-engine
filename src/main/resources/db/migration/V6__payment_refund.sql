-- 결제수단, 회수, 결제 시도 (payment)
CREATE TABLE payment_methods (
    id             uuid PRIMARY KEY,
    customer_id    uuid NOT NULL,
    provider       text NOT NULL,
    token_ref      text NOT NULL,               -- 결제사가 준 토큰. 카드번호는 저장하지 않는다
    masked_display text NOT NULL,
    status         text NOT NULL CHECK (status IN ('ACTIVE', 'REPLACED')),
    created_at     timestamptz NOT NULL
);
CREATE UNIQUE INDEX uq_active_method ON payment_methods (customer_id) WHERE status = 'ACTIVE';

-- 채권 하나의 자동 회수(R04). 채권마다 하나이고 재시도 횟수를 여기서 센다.
CREATE TABLE collection_cases (
    receivable_id           uuid PRIMARY KEY REFERENCES receivables,
    customer_id             uuid NOT NULL,
    dunning_policy_id       uuid NOT NULL REFERENCES policy_versions,
    initial_collection_date date NOT NULL,  -- 재시도 간격을 세는 기준일. 끝난 회수를 다시 시작하면 바뀐다(Q34)
    next_attempt_on         date,
    attempts_sent           int  NOT NULL DEFAULT 0 CHECK (attempts_sent >= 0),  -- 다시 시작해도 0으로 돌아가지 않는다
    max_attempts            int  NOT NULL CHECK (max_attempts > 0),  -- 첫 결제 + 재시도
    status                  text NOT NULL CHECK (status IN
        ('SCHEDULED', 'IN_FLIGHT', 'VERIFYING', 'WAITING_RETRY', 'NEEDS_METHOD', 'EXHAUSTED', 'STOPPED', 'CLOSED')),
    stop_reason             text,
    created_at              timestamptz NOT NULL,
    CONSTRAINT ck_retry_limit CHECK (attempts_sent <= max_attempts),
    CHECK (status <> 'STOPPED' OR stop_reason IS NOT NULL)
);
CREATE INDEX ON collection_cases (status, next_attempt_on);

CREATE TABLE payment_attempts (
    id                   uuid PRIMARY KEY,
    receivable_id        uuid   NOT NULL REFERENCES collection_cases,
    customer_id          uuid   NOT NULL,
    attempt_no           int    NOT NULL CHECK (attempt_no > 0),
    amount               bigint NOT NULL CHECK (amount > 0),
    provider             text   NOT NULL,
    payment_method_id    uuid   NOT NULL REFERENCES payment_methods,
    provider_request_key text   NOT NULL,       -- 같은 시도를 다시 보낼 때 바뀌지 않는다
    status               text   NOT NULL CHECK (status IN
        ('PREPARED', 'CANCELLED_UNSENT', 'DISPATCHING', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    failure_class        text   CHECK (failure_class IN ('TRANSIENT', 'LIMIT_EXCEEDED', 'METHOD_INVALID', 'OTHER')),
    provider_txn_id      text,
    receipt_id           uuid   REFERENCES receipts,
    prepared_at          timestamptz NOT NULL,
    dispatched_at        timestamptz,
    resolved_at          timestamptz,
    CONSTRAINT uq_attempt_no UNIQUE (receivable_id, attempt_no),
    CONSTRAINT uq_provider_key UNIQUE (provider, provider_request_key),
    -- 결과의 증거가 있어야 성공이나 실패로 끝난다(R04-01).
    CONSTRAINT ck_attempt_evidence CHECK (
        (status = 'FAILED') = (failure_class IS NOT NULL)
        AND (status <> 'SUCCEEDED' OR (provider_txn_id IS NOT NULL AND receipt_id IS NOT NULL))
        AND (status IN ('SUCCEEDED', 'FAILED', 'CANCELLED_UNSENT')) = (resolved_at IS NOT NULL)
        AND (status IN ('PREPARED', 'CANCELLED_UNSENT')) = (dispatched_at IS NULL))
);
-- 결과를 모르는 시도가 있으면 새 시도를 만들 수 없다(R03-04).
CREATE UNIQUE INDEX uq_unresolved_attempt ON payment_attempts (receivable_id)
    WHERE status IN ('PREPARED', 'DISPATCHING', 'UNKNOWN');
CREATE INDEX ON payment_attempts (status, prepared_at);

-- 환불 (finance.refund)
CREATE TABLE refunds (
    id                   uuid PRIMARY KEY,
    receipt_id           uuid   NOT NULL,
    customer_id          uuid   NOT NULL,
    amount               bigint NOT NULL CHECK (amount > 0),
    status               text   NOT NULL CHECK (status IN ('REQUESTED', 'DISPATCHING', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    provider             text   NOT NULL,
    provider_request_key text   NOT NULL,
    provider_txn_id      text,
    approval_id          uuid   NOT NULL UNIQUE REFERENCES approval_requests,
    reason               text   NOT NULL,
    requested_at         timestamptz NOT NULL,
    dispatched_at        timestamptz,
    resolved_at          timestamptz,
    failure_reason       text,
    FOREIGN KEY (receipt_id, customer_id) REFERENCES receipts (id, customer_id),
    CONSTRAINT uq_refund_provider_key UNIQUE (provider, provider_request_key),
    CONSTRAINT ck_refund_evidence CHECK (
        (status = 'SUCCEEDED') = (provider_txn_id IS NOT NULL)
        AND (status = 'FAILED') = (failure_reason IS NOT NULL)
        AND (status IN ('SUCCEEDED', 'FAILED')) = (resolved_at IS NOT NULL))
);
CREATE INDEX ON refunds (receipt_id);
CREATE INDEX ON refunds (status, requested_at);
ALTER TABLE receipt_returns ADD FOREIGN KEY (refund_id) REFERENCES refunds;
ALTER TABLE receipt_movements ADD FOREIGN KEY (refund_id) REFERENCES refunds;
