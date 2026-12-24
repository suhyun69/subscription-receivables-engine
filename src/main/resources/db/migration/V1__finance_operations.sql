-- 거래, 변경 이력, 승인, 마감 상태, 외부 요청 차단 (finance, receivables)
-- 모든 테이블의 기본 권한은 SELECT와 INSERT뿐이다. 고칠 수 있는 열은 V9에서 하나씩 연다.

-- 고객별 락(A04). 고객의 금액을 바꾸는 거래는 이 행을 잠근 뒤에 읽고 쓴다.
CREATE TABLE customer_locks (
    customer_id uuid PRIMARY KEY,
    locked_at   timestamptz
);

-- 거래 한 번. 한 트랜잭션에서 일어난 모든 변경이 이 번호로 묶인다.
CREATE TABLE financial_operations (
    id            uuid PRIMARY KEY,
    operation_key text        NOT NULL UNIQUE,
    type          text        NOT NULL,
    customer_id   uuid,
    actor_id      text        NOT NULL,
    reason        text,
    approval_id   uuid,
    occurred_on   date        NOT NULL,  -- 실제로 일어난 날
    posting_date  date        NOT NULL,  -- 금액이 귀속되는 날. 마감됐으면 다음 열린 날짜(Q24)
    recorded_at   timestamptz NOT NULL,
    CHECK (posting_date >= occurred_on)
);

-- 요청 번호(R03-08). 같은 번호는 한 번만 처리하고 저장된 결과를 돌려준다.
CREATE TABLE idempotency_records (
    scope        text        NOT NULL,
    key          text        NOT NULL,
    payload_hash text        NOT NULL,
    operation_id uuid        NOT NULL,
    result       jsonb,
    created_at   timestamptz NOT NULL,
    PRIMARY KEY (scope, key)
);

-- 변경 이력(R06-03, R01-08)
CREATE TABLE audit_logs (
    id             uuid PRIMARY KEY,
    operation_id   uuid        NOT NULL REFERENCES financial_operations,
    actor_id       text        NOT NULL,
    action         text        NOT NULL,
    entity_type    text        NOT NULL,
    entity_id      uuid        NOT NULL,
    before_value   jsonb,
    after_value    jsonb,
    effective_date date        NOT NULL,
    reason         text,
    approval_id    uuid,
    recorded_at    timestamptz NOT NULL
);
CREATE INDEX ON audit_logs (entity_type, entity_id, recorded_at);
CREATE INDEX ON audit_logs (operation_id);

-- 승인(R07-07, Q04)
CREATE TABLE approval_requests (
    id                    uuid PRIMARY KEY,
    type                  text        NOT NULL,
    customer_id           uuid        NOT NULL,
    target_id             uuid        NOT NULL,
    proposal              jsonb       NOT NULL,  -- 승인받을 내용. 실행할 때 이 값을 그대로 쓴다
    observed_state        text        NOT NULL,  -- 요청할 때 본 잔액과 금액. 달라지면 다시 승인받는다
    reason                text        NOT NULL,
    status                text        NOT NULL
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'STALE', 'EXECUTED')),
    requested_by          text        NOT NULL,
    requested_at          timestamptz NOT NULL,
    decided_by            text,
    decided_at            timestamptz,
    decision_reason       text,
    executed_operation_id uuid UNIQUE REFERENCES financial_operations,
    CHECK (decided_by <> requested_by),
    CHECK (status NOT IN ('APPROVED', 'REJECTED', 'EXECUTED') OR (decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CHECK ((status = 'EXECUTED') = (executed_operation_id IS NOT NULL))
);
CREATE INDEX ON approval_requests (status, requested_at);
CREATE INDEX ON approval_requests (target_id);
ALTER TABLE financial_operations ADD FOREIGN KEY (approval_id) REFERENCES approval_requests;
ALTER TABLE audit_logs ADD FOREIGN KEY (approval_id) REFERENCES approval_requests;

-- 마감된 마지막 날짜. 금액 거래는 이 행을 공유로 잠그고 마감은 배타로 잠근다.
CREATE TABLE posting_gate (
    id             smallint PRIMARY KEY CHECK (id = 1),
    closed_through date NOT NULL
);
INSERT INTO posting_gate VALUES (1, DATE '1999-12-31');

-- 마감 기록. 월 단위로 마감한다(Q24).
CREATE TABLE close_periods (
    period_start date PRIMARY KEY CHECK (extract(day FROM period_start) = 1),
    period_end   date        NOT NULL UNIQUE,
    closed_by    text        NOT NULL,
    closed_at    timestamptz NOT NULL,
    operation_id uuid        NOT NULL REFERENCES financial_operations,
    CHECK (period_end = (period_start + interval '1 month' - interval '1 day')::date)
);

-- 결제와 환불 요청의 차단 상태(R08-06). 설정의 복구 번호와 recovery_epoch가 다르면 막힌 것이다.
CREATE TABLE external_request_gate (
    id               smallint PRIMARY KEY CHECK (id = 1),
    enabled          boolean NOT NULL,
    recovery_epoch   bigint  NOT NULL,  -- 마지막으로 켰을 때의 복구 번호
    reconciled_epoch bigint  NOT NULL,  -- 마지막으로 대조를 끝낸 복구 번호
    changed_by       text,
    changed_at       timestamptz
);
INSERT INTO external_request_gate VALUES (1, true, 0, 0, NULL, NULL);
