-- 외부 자료와 비교 (reconciliation). 정산금과 수수료는 여기에만 있고 수납이나 채권을 만들지 않는다(R09-04).
CREATE TABLE external_transactions (
    id              uuid PRIMARY KEY,
    source          text   NOT NULL,
    account         text   NOT NULL,
    external_txn_id text   NOT NULL,
    type            text   NOT NULL CHECK (type IN
        ('CARD_PAYMENT', 'BANK_DEPOSIT', 'REFUND', 'CHARGEBACK', 'PROVIDER_SETTLEMENT', 'PROVIDER_FEE')),
    amount          bigint NOT NULL CHECK (amount > 0),
    occurred_at     timestamptz NOT NULL,
    result          text   CHECK (result IN ('MATCHED', 'DIFFERENT', 'NOT_CUSTOMER_MONEY')),
    registered_by   text   NOT NULL,
    registered_at   timestamptz NOT NULL,
    UNIQUE (source, account, external_txn_id, type),
    CHECK (type NOT IN ('PROVIDER_SETTLEMENT', 'PROVIDER_FEE') OR result IS NULL OR result = 'NOT_CUSTOMER_MONEY')
);

CREATE TABLE reconciliation_cases (
    id                      uuid PRIMARY KEY,
    categories              text[] NOT NULL,
    external_transaction_id uuid REFERENCES external_transactions,
    internal_type           text,
    internal_id             uuid,
    amount_difference       bigint,
    detail                  text NOT NULL,
    status                  text NOT NULL CHECK (status IN ('OPEN', 'INVESTIGATING', 'CLOSED')),
    owner                   text,
    cause                   text,
    resolution              text,
    opened_at               timestamptz NOT NULL,
    closed_at               timestamptz,
    CHECK (cardinality(categories) > 0 AND categories <@ ARRAY
        ['MISSING', 'DUPLICATE', 'AMOUNT_MISMATCH', 'TIMING_DIFFERENCE', 'CUSTOMER_UNMATCHED']),
    -- 종료한 차이에는 담당자, 원인, 조치 내역이 있다(R09-03).
    CONSTRAINT ck_case_closed CHECK (status <> 'CLOSED'
        OR (owner IS NOT NULL AND cause IS NOT NULL AND resolution IS NOT NULL AND closed_at IS NOT NULL))
);
CREATE INDEX ON reconciliation_cases (status, opened_at);
