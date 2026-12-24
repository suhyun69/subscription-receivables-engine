-- 수납과 충당 (collections)
CREATE TABLE receipts (
    id                 uuid PRIMARY KEY,
    customer_id        uuid,                    -- 입금자를 모르면 비어 있고, 한 번 정하면 바뀌지 않는다
    method             text   NOT NULL CHECK (method IN ('CARD', 'BANK_TRANSFER', 'OTHER')),
    source             text   NOT NULL,
    source_account     text   NOT NULL,
    external_txn_id    text   NOT NULL,
    payer_name         text,
    proof_ref          text   NOT NULL,
    received_at        timestamptz NOT NULL,
    gross              bigint NOT NULL CHECK (gross > 0),   -- G 받은 금액
    returned           bigint NOT NULL DEFAULT 0,           -- R 반환이 확인된 금액
    allocated          bigint NOT NULL DEFAULT 0,           -- A 유효 충당액
    reserved           bigint NOT NULL DEFAULT 0,           -- H 결과를 기다리는 환불 금액(Q10)
    last_seq           int    NOT NULL DEFAULT 0,
    operation_id       uuid   NOT NULL REFERENCES financial_operations,
    recorded_at        timestamptz NOT NULL,
    UNIQUE (id, customer_id),
    -- 같은 외부 거래는 한 번만 반영한다(R03-05).
    CONSTRAINT uq_receipt_txn UNIQUE (source, source_account, external_txn_id),
    CONSTRAINT ck_receipt_balance CHECK (returned >= 0 AND allocated >= 0 AND reserved >= 0
        AND returned <= gross AND allocated <= gross AND reserved <= gross
        AND returned + allocated + reserved <= gross),
    -- 고객을 모르는 돈은 충당하거나 환불하지 않는다(R05-06).
    CONSTRAINT ck_receipt_customer CHECK (customer_id IS NOT NULL OR (allocated = 0 AND reserved = 0))
);
CREATE INDEX ON receipts (customer_id, received_at);

CREATE FUNCTION reject_receipt_owner_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '수납의 고객은 한 번만 정할 수 있다: %', OLD.id USING ERRCODE = 'restrict_violation';
END $$;
CREATE TRIGGER owner_is_final BEFORE UPDATE OF customer_id ON receipts
    FOR EACH ROW WHEN (OLD.customer_id IS NOT NULL AND NEW.customer_id IS DISTINCT FROM OLD.customer_id)
    EXECUTE FUNCTION reject_receipt_owner_change();

-- 충당은 양수, 충당 취소는 원래 충당을 가리키는 음수 행이다(R05-07).
CREATE TABLE allocations (
    id                     uuid PRIMARY KEY,
    receipt_id             uuid   NOT NULL,
    receivable_id          uuid   NOT NULL,
    customer_id            uuid   NOT NULL,
    amount                 bigint NOT NULL,
    reverses_allocation_id uuid,
    reason                 text   NOT NULL,
    actor_id               text   NOT NULL,
    operation_id           uuid   NOT NULL REFERENCES financial_operations,
    posting_date           date   NOT NULL,
    recorded_at            timestamptz NOT NULL,
    -- 기록한 순서. 한 거래의 충당은 저장 시각이 같아 시각으로는 최근 것을 가릴 수 없다(Q05).
    seq                    bigint GENERATED ALWAYS AS IDENTITY,
    UNIQUE (id, receipt_id, receivable_id),
    UNIQUE (id, receivable_id),
    -- 수납과 채권의 고객이 같아야 한다.
    FOREIGN KEY (receipt_id, customer_id) REFERENCES receipts (id, customer_id),
    FOREIGN KEY (receivable_id, customer_id) REFERENCES receivables (id, customer_id),
    FOREIGN KEY (reverses_allocation_id, receipt_id, receivable_id) REFERENCES allocations (id, receipt_id, receivable_id),
    CONSTRAINT ck_allocation_sign CHECK (CASE WHEN reverses_allocation_id IS NULL THEN amount > 0 ELSE amount < 0 END)
);
CREATE INDEX ON allocations (receipt_id);
CREATE INDEX ON allocations (receivable_id, seq);
CREATE INDEX ON allocations (reverses_allocation_id);

-- 충당 취소의 누계는 원래 충당액을 넘지 않는다(R05-07). 동시에 취소하는 것은 고객 락이 막는다.
CREATE FUNCTION check_allocation_reversal() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    original bigint;
BEGIN
    SELECT amount INTO original FROM allocations
        WHERE id = NEW.reverses_allocation_id AND reverses_allocation_id IS NULL;
    IF original IS NULL OR original + (SELECT coalesce(sum(amount), 0) FROM allocations
            WHERE reverses_allocation_id = NEW.reverses_allocation_id) + NEW.amount < 0 THEN
        RAISE EXCEPTION '취소액이 원래 충당액을 넘는다: %', NEW.reverses_allocation_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_allocation_reversal';
    END IF;
    RETURN NEW;
END $$;

ALTER TABLE receivable_movements ADD CONSTRAINT fk_ar_allocation
    FOREIGN KEY (allocation_id, receivable_id) REFERENCES allocations (id, receivable_id);

-- 환불, 결제 취소, 차지백이 확인된 외부 거래
CREATE TABLE receipt_returns (
    id              uuid PRIMARY KEY,
    receipt_id      uuid   NOT NULL REFERENCES receipts,
    kind            text   NOT NULL CHECK (kind IN ('REFUND', 'CHARGEBACK', 'CANCELLATION')),
    amount          bigint NOT NULL CHECK (amount > 0),
    source          text   NOT NULL,
    external_txn_id text   NOT NULL,
    refund_id       uuid UNIQUE,                -- V6에서 외래 키를 건다
    operation_id    uuid   NOT NULL REFERENCES financial_operations,
    occurred_at     timestamptz NOT NULL,
    recorded_at     timestamptz NOT NULL,
    CONSTRAINT uq_return_txn UNIQUE (source, external_txn_id),
    CHECK ((kind = 'REFUND') = (refund_id IS NOT NULL))
);
CREATE INDEX ON receipt_returns (receipt_id);

CREATE TABLE receipt_movements (
    id              uuid PRIMARY KEY,
    receipt_id      uuid   NOT NULL REFERENCES receipts,
    seq             int    NOT NULL CHECK (seq > 0),
    operation_id    uuid   NOT NULL REFERENCES financial_operations,
    kind            text   NOT NULL,
    amount          bigint NOT NULL,            -- 쓸 수 있는 금액(G - R - A - H) 기준 부호
    available_after bigint NOT NULL CHECK (available_after >= 0),
    allocation_id   uuid   UNIQUE REFERENCES allocations,
    return_id       uuid   REFERENCES receipt_returns,
    refund_id       uuid,                       -- V6에서 외래 키를 건다
    occurred_on     date   NOT NULL,
    posting_date    date   NOT NULL,
    recorded_at     timestamptz NOT NULL,
    CONSTRAINT uq_receipt_seq UNIQUE (receipt_id, seq),
    CONSTRAINT ck_receipt_kind CHECK (CASE
        WHEN kind IN ('RECEIVE', 'UNALLOCATE', 'REFUND_RELEASED') THEN amount > 0
        WHEN kind IN ('ALLOCATE', 'REFUND_RESERVED') THEN amount < 0
        WHEN kind = 'RETURN' THEN amount <= 0   -- 묶어 둔 돈이 나가면 쓸 수 있는 금액은 그대로다
        ELSE false END),
    CONSTRAINT ck_receipt_source CHECK (
        (kind IN ('ALLOCATE', 'UNALLOCATE')) = (allocation_id IS NOT NULL)
        AND (kind = 'RETURN') = (return_id IS NOT NULL)
        AND (kind NOT IN ('REFUND_RESERVED', 'REFUND_RELEASED') OR refund_id IS NOT NULL)),
    CONSTRAINT ck_receipt_dates CHECK (posting_date >= occurred_on)
);
CREATE UNIQUE INDEX uq_receive ON receipt_movements (receipt_id) WHERE kind = 'RECEIVE';
CREATE INDEX ON receipt_movements (operation_id);
CREATE TRIGGER ck_posting_open BEFORE INSERT ON receipt_movements
    FOR EACH ROW EXECUTE FUNCTION reject_closed_posting();
CREATE TRIGGER ck_allocation_reversal BEFORE INSERT ON allocations
    FOR EACH ROW WHEN (NEW.reverses_allocation_id IS NOT NULL) EXECUTE FUNCTION check_allocation_reversal();
