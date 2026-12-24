-- 채권 원장 (receivables). 금액의 원천은 receivable_movements이고 receivables의 금액은 조회용 값이다(A05).
CREATE TABLE receivables (
    id               uuid PRIMARY KEY,
    cycle_id         uuid   NOT NULL CONSTRAINT uq_receivable_cycle UNIQUE REFERENCES billing_cycles,
    subscription_id  uuid   NOT NULL,
    customer_id      uuid   NOT NULL,
    due_date         date   NOT NULL,
    zero_charge      boolean NOT NULL,          -- 0원으로 확정한 회차(Q19)
    disputed         boolean NOT NULL DEFAULT false,
    principal        bigint NOT NULL DEFAULT 0, -- P 순확정액
    allocated        bigint NOT NULL DEFAULT 0, -- A 유효 충당액
    written_off      bigint NOT NULL DEFAULT 0, -- W 상각액
    balance          bigint NOT NULL DEFAULT 0, -- B 미수잔액
    last_seq         int    NOT NULL DEFAULT 0,
    last_movement_at timestamptz,
    opened_at        timestamptz NOT NULL,
    UNIQUE (id, customer_id),
    FOREIGN KEY (subscription_id, customer_id) REFERENCES subscriptions (id, customer_id),
    CONSTRAINT ck_ar_balance CHECK (principal >= 0 AND allocated >= 0 AND written_off >= 0 AND balance >= 0
        AND balance = principal - allocated - written_off)
);
CREATE INDEX ON receivables (customer_id, due_date);
CREATE INDEX ON receivables (subscription_id);
CREATE INDEX ON receivables (due_date) WHERE balance > 0;

CREATE TABLE receivable_movements (
    id                   uuid PRIMARY KEY,
    receivable_id        uuid   NOT NULL REFERENCES receivables,
    seq                  int    NOT NULL CHECK (seq > 0),
    operation_id         uuid   NOT NULL REFERENCES financial_operations,
    kind                 text   NOT NULL,
    amount               bigint NOT NULL,       -- 미수잔액 기준 부호
    balance_after        bigint NOT NULL CHECK (balance_after >= 0),
    invoice_id           uuid   REFERENCES invoices,
    allocation_id        uuid,                  -- V5에서 외래 키를 건다
    reverses_movement_id uuid,
    reason               text,
    occurred_on          date   NOT NULL,
    posting_date         date   NOT NULL,
    recorded_at          timestamptz NOT NULL,
    CONSTRAINT uq_ar_seq UNIQUE (receivable_id, seq),
    UNIQUE (id, receivable_id),
    -- 같은 거래에서 같은 근거로 두 번 기록하지 않는다.
    CONSTRAINT uq_ar_line UNIQUE NULLS NOT DISTINCT
        (operation_id, receivable_id, kind, invoice_id, allocation_id, reverses_movement_id),
    CONSTRAINT fk_ar_reverses FOREIGN KEY (reverses_movement_id, receivable_id)
        REFERENCES receivable_movements (id, receivable_id),
    CONSTRAINT ck_ar_kind CHECK (CASE
        WHEN kind IN ('ORIGIN', 'ADD_CHARGE', 'REISSUE_CHARGE', 'REVERSE_CREDIT', 'UNALLOCATE', 'REVERSE_WRITE_OFF')
            THEN amount > 0
        WHEN kind IN ('CREDIT', 'VOID', 'REVERSE_ADD_CHARGE', 'ALLOCATE', 'WRITE_OFF') THEN amount < 0
        ELSE false END),
    CONSTRAINT ck_ar_source CHECK (
        (kind IN ('ALLOCATE', 'UNALLOCATE')) = (allocation_id IS NOT NULL)
        AND (kind IN ('REVERSE_CREDIT', 'REVERSE_ADD_CHARGE', 'REVERSE_WRITE_OFF')) = (reverses_movement_id IS NOT NULL)
        AND (kind IN ('ALLOCATE', 'UNALLOCATE', 'WRITE_OFF', 'REVERSE_WRITE_OFF')) = (invoice_id IS NULL)),
    CONSTRAINT ck_ar_dates CHECK (posting_date >= occurred_on)
);
CREATE UNIQUE INDEX uq_ar_origin ON receivable_movements (receivable_id) WHERE kind = 'ORIGIN';
CREATE INDEX ON receivable_movements (receivable_id, posting_date, recorded_at);
CREATE INDEX ON receivable_movements (operation_id);
CREATE INDEX ON receivable_movements (reverses_movement_id);

-- 마감된 날짜에는 기록할 수 없다(R08-04).
CREATE FUNCTION reject_closed_posting() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.posting_date <= (SELECT closed_through FROM posting_gate WHERE id = 1) THEN
        RAISE EXCEPTION '마감된 날짜에는 기록할 수 없다: %', NEW.posting_date
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_posting_open';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ck_posting_open BEFORE INSERT ON receivable_movements
    FOR EACH ROW EXECUTE FUNCTION reject_closed_posting();
