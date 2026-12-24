-- 송금 환불(Q43), 수납 취소와 재등록(Q44, Q45), 반영하지 못한 차지백의 처리(Q49)

-- 담당자가 직접 송금하는 환불은 결제사에 보내는 단계를 거치지 않고, 송금 거래번호와 증빙이 있어야 확정된다.
ALTER TABLE refunds
    ADD COLUMN proof_ref text,
    ADD CONSTRAINT ck_refund_manual CHECK (provider <> 'MANUAL_TRANSFER'
        OR (status IN ('REQUESTED', 'SUCCEEDED', 'FAILED') AND dispatched_at IS NULL
            AND (status <> 'SUCCEEDED' OR proof_ref IS NOT NULL)));
GRANT UPDATE (proof_ref) ON refunds TO ${app_role};

-- 수납 취소는 수납 전액의 반환 한 건으로 남는다. 외부 거래가 아니므로 출처를 따로 두고 번호는 수납의 번호를 쓴다.
ALTER TABLE receipt_returns ADD CONSTRAINT ck_receipt_reversal CHECK (source <> 'RECEIPT_REVERSAL'
    OR (kind = 'CANCELLATION' AND external_txn_id = receipt_id::text));

-- 처음 등록은 거래번호마다 하나, 재등록은 취소된 수납마다 하나다(R03-05).
ALTER TABLE receipts ADD COLUMN replaces_receipt_id uuid REFERENCES receipts;
ALTER TABLE receipts DROP CONSTRAINT uq_receipt_txn;
CREATE UNIQUE INDEX uq_receipt_txn ON receipts (source, source_account, external_txn_id) WHERE replaces_receipt_id IS NULL;
CREATE UNIQUE INDEX uq_receipt_replaces ON receipts (replaces_receipt_id);
CREATE INDEX ON receipts (source, source_account, external_txn_id);

CREATE FUNCTION check_receipt_replacement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM receipts r JOIN receipt_returns v ON v.receipt_id = r.id AND v.source = 'RECEIPT_REVERSAL'
            WHERE r.id = NEW.replaces_receipt_id AND r.source = NEW.source AND r.source_account = NEW.source_account
              AND r.external_txn_id = NEW.external_txn_id) THEN
        RAISE EXCEPTION '취소된 같은 거래의 수납만 다시 등록할 수 있다: %', NEW.replaces_receipt_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_receipt_replaces';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ck_receipt_replaces BEFORE INSERT ON receipts
    FOR EACH ROW WHEN (NEW.replaces_receipt_id IS NOT NULL) EXECUTE FUNCTION check_receipt_replacement();

-- 내부 금액과 맞지 않아 반영하지 못한 차지백과 강제 취소. 처리하지 않은 것이 있으면 그 수납의 환불을 막는다.
CREATE TABLE held_returns (
    id                      uuid PRIMARY KEY,
    receipt_id              uuid   NOT NULL REFERENCES receipts,
    kind                    text   NOT NULL CHECK (kind IN ('CHARGEBACK', 'CANCELLATION')),
    amount                  bigint NOT NULL CHECK (amount > 0),
    source                  text   NOT NULL,
    external_txn_id         text   NOT NULL,
    occurred_at             timestamptz NOT NULL,
    operation_id            uuid   NOT NULL REFERENCES financial_operations,
    resolution              text   CHECK (resolution IN ('REFLECT', 'RELEASE')),  -- 비어 있으면 아직 처리하지 않았다
    resolution_operation_id uuid   REFERENCES financial_operations,
    CONSTRAINT uq_held_return_txn UNIQUE (source, external_txn_id),
    CHECK ((resolution IS NULL) = (resolution_operation_id IS NULL))
);
CREATE INDEX ON held_returns (receipt_id);
GRANT SELECT, INSERT ON held_returns TO ${app_role};
GRANT UPDATE (resolution, resolution_operation_id) ON held_returns TO ${app_role};
