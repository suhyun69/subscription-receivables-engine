-- 회차, 청구 문서, 산정 근거 (billing)
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE billing_cycles (
    id               uuid PRIMARY KEY,
    subscription_id  uuid NOT NULL REFERENCES subscriptions,
    cycle_number     int  NOT NULL CHECK (cycle_number > 0),
    kind             text NOT NULL CHECK (kind IN ('REGULAR', 'STUB')),  -- STUB은 기준일 변경의 보정 회차(Q13)
    service_start    date NOT NULL,
    service_end      date NOT NULL,
    reference_start  date NOT NULL,  -- 일할 계산의 분모가 되는 한 달
    reference_end    date NOT NULL,
    billing_date     date NOT NULL,
    due_date         date NOT NULL,
    collection_date  date NOT NULL,
    status           text NOT NULL CHECK (status IN ('PLANNED', 'FINALIZED')),
    term_id          uuid REFERENCES subscription_terms,
    discount_ordinal int,            -- 첫 N개월 할인에서 몇 번째 회차인가(Q17)
    finalized_on     date,
    created_at       timestamptz NOT NULL,
    version          bigint NOT NULL,
    CONSTRAINT uq_cycle UNIQUE (subscription_id, cycle_number),
    CONSTRAINT ck_cycle_range CHECK (service_start < service_end AND reference_start < reference_end),
    CONSTRAINT ck_cycle_finalized CHECK ((status = 'FINALIZED') = (finalized_on IS NOT NULL AND term_id IS NOT NULL)),
    CONSTRAINT ck_due_after_finalize CHECK (due_date >= billing_date AND (finalized_on IS NULL OR due_date >= finalized_on)),
    CONSTRAINT ex_cycle_overlap EXCLUDE USING gist
        (subscription_id WITH =, daterange(service_start, service_end, '[)') WITH &&)
);
CREATE INDEX ON billing_cycles (status, billing_date);

-- 확정한 회차에서 바꿀 수 있는 날짜는 자동결제 예정일뿐이다(R02-03, R02-09).
CREATE FUNCTION protect_finalized_cycle() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW) - 'collection_date' - 'version') <> (to_jsonb(OLD) - 'collection_date' - 'version') THEN
        RAISE EXCEPTION '확정한 회차는 바꿀 수 없다: %', OLD.id USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER finalized_is_final BEFORE UPDATE ON billing_cycles
    FOR EACH ROW WHEN (OLD.status = 'FINALIZED') EXECUTE FUNCTION protect_finalized_cycle();

CREATE TABLE pricing_snapshots (
    id                uuid PRIMARY KEY,
    input             jsonb NOT NULL,
    output            jsonb NOT NULL,
    algorithm_version text  NOT NULL,
    created_at        timestamptz NOT NULL
);

-- 확정된 청구 문서. 저장한 뒤에는 고치지 않는다(R07-01). 취소됐는지는 VOID_NOTE가 있는지로 안다.
CREATE TABLE invoices (
    id           uuid PRIMARY KEY,
    cycle_id     uuid   NOT NULL REFERENCES billing_cycles,
    document_no  text   NOT NULL UNIQUE,
    kind         text   NOT NULL CHECK (kind IN ('ORIGINAL', 'DEBIT_NOTE', 'CREDIT_NOTE', 'VOID_NOTE', 'REPLACEMENT')),
    amount       bigint NOT NULL,
    due_date     date,               -- 갚아야 하는 문서에만 있다
    root_id      uuid   NOT NULL REFERENCES invoices,  -- 회차의 원본. 원본은 자기 자신이다
    voids_id     uuid   CONSTRAINT uq_voided_once UNIQUE REFERENCES invoices,
    replaces_id  uuid   CONSTRAINT uq_replaced_once UNIQUE,
    snapshot_id  uuid   REFERENCES pricing_snapshots,
    reason       text,
    operation_id uuid   NOT NULL REFERENCES financial_operations,
    issued_on    date   NOT NULL,
    created_at   timestamptz NOT NULL,
    CONSTRAINT ck_invoice_sign CHECK (CASE kind
        WHEN 'ORIGINAL' THEN amount >= 0 WHEN 'REPLACEMENT' THEN amount >= 0
        WHEN 'DEBIT_NOTE' THEN amount > 0 WHEN 'CREDIT_NOTE' THEN amount < 0 ELSE amount <= 0 END),
    CONSTRAINT ck_invoice_links CHECK (
        (kind = 'ORIGINAL') = (root_id = id)
        AND (kind = 'VOID_NOTE') = (voids_id IS NOT NULL)
        AND (kind = 'REPLACEMENT') = (replaces_id IS NOT NULL)),
    CONSTRAINT ck_invoice_due CHECK ((kind IN ('ORIGINAL', 'DEBIT_NOTE', 'REPLACEMENT')) = (due_date IS NOT NULL)),
    CONSTRAINT ck_invoice_basis CHECK (kind NOT IN ('ORIGINAL', 'REPLACEMENT') OR snapshot_id IS NOT NULL),
    CONSTRAINT ck_invoice_reason CHECK (kind = 'ORIGINAL' OR reason IS NOT NULL),
    -- 대체 청구는 VOID_NOTE로 취소된 문서만 가리킬 수 있다(R03-06).
    CONSTRAINT fk_replaces_voided FOREIGN KEY (replaces_id) REFERENCES invoices (voids_id)
);
CREATE UNIQUE INDEX uq_original_invoice ON invoices (cycle_id) WHERE kind = 'ORIGINAL';
CREATE INDEX ON invoices (cycle_id);
CREATE SEQUENCE invoice_document_seq;

CREATE TABLE invoice_lines (
    invoice_id       uuid   NOT NULL REFERENCES invoices,
    line_no          int    NOT NULL CHECK (line_no > 0),
    type             text   NOT NULL CHECK (type IN
        ('PLAN_FEE', 'PERCENT_DISCOUNT', 'FIXED_DISCOUNT', 'UPGRADE_DIFFERENCE', 'ADJUSTMENT')),
    amount           bigint NOT NULL,
    quantity_days    int,            -- 일할 계산한 제공 일수와 기준 일수
    denominator_days int,
    description      text   NOT NULL,
    PRIMARY KEY (invoice_id, line_no),
    CHECK ((quantity_days IS NULL) = (denominator_days IS NULL)),
    CHECK (quantity_days > 0 AND denominator_days > 0),
    CHECK (type NOT IN ('PERCENT_DISCOUNT', 'FIXED_DISCOUNT') OR amount <= 0)
);

-- 산정 항목의 합은 문서 금액과 같다(R02-08). 커밋할 때 검사한다.
CREATE FUNCTION check_invoice_total() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target uuid := CASE WHEN TG_TABLE_NAME = 'invoices' THEN (to_jsonb(NEW) ->> 'id')::uuid
                        ELSE (to_jsonb(NEW) ->> 'invoice_id')::uuid END;
BEGIN
    IF (SELECT amount FROM invoices WHERE id = target)
       IS DISTINCT FROM (SELECT coalesce(sum(amount), 0) FROM invoice_lines WHERE invoice_id = target) THEN
        RAISE EXCEPTION '산정 항목의 합이 청구 금액과 다르다: %', target
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_invoice_total';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER ck_invoice_total AFTER INSERT ON invoices
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_invoice_total();
CREATE CONSTRAINT TRIGGER ck_invoice_total AFTER INSERT ON invoice_lines
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_invoice_total();

-- 요금제 변경으로 생긴 금액은 추가 청구, 차감, 다음 회차 반영 중 하나로 한 번만 기록한다(R02-05).
CREATE TABLE plan_change_settlements (
    change_id    uuid PRIMARY KEY REFERENCES scheduled_changes,
    kind         text   NOT NULL CHECK (kind IN ('ADD_CHARGE', 'CREDIT', 'NEXT_CYCLE')),
    amount       bigint NOT NULL,
    invoice_id   uuid   UNIQUE REFERENCES invoices,
    operation_id uuid   NOT NULL REFERENCES financial_operations,
    CHECK ((kind = 'NEXT_CYCLE') = (invoice_id IS NULL))
);
