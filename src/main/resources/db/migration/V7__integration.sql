-- 외부 전달과 수신 (integration)
-- outbox_events와 deliveries의 첫 행은 거래 실행기가 업무 거래와 같은 트랜잭션에서 넣는다(R06-04).
CREATE TABLE outbox_events (
    event_id       uuid PRIMARY KEY,
    position       bigint GENERATED ALWAYS AS IDENTITY UNIQUE,  -- 고객 락 아래에서 넣으므로 같은 대상 안에서는 순서다
    type           text   NOT NULL,
    schema_version int    NOT NULL,
    aggregate_type text   NOT NULL,
    aggregate_id   uuid   NOT NULL,
    customer_id    uuid,
    payload        jsonb  NOT NULL,
    operation_id   uuid   NOT NULL REFERENCES financial_operations,
    occurred_at    timestamptz NOT NULL
);
CREATE INDEX ON outbox_events (aggregate_type, aggregate_id, position);

CREATE TABLE deliveries (
    event_id        uuid NOT NULL REFERENCES outbox_events,
    destination     text NOT NULL CHECK (destination IN ('CUSTOMER_NOTIFICATION', 'EXTERNAL_SYSTEM')),
    -- DEAD는 다섯 번 실패해 담당자 목록에 오른 것, HANDLED는 담당자가 처리한 것이다(Q26).
    status          text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACKED', 'DEAD', 'HANDLED')),
    attempts        int  NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL,
    leased_until    timestamptz,
    last_error      text,
    finished_at     timestamptz,
    handled_by      text,
    handled_reason  text,
    PRIMARY KEY (event_id, destination),
    CHECK (status <> 'HANDLED' OR (handled_by IS NOT NULL AND handled_reason IS NOT NULL)),
    CHECK ((status IN ('ACKED', 'HANDLED')) = (finished_at IS NOT NULL))
);
CREATE INDEX ON deliveries (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ON deliveries (status) WHERE status = 'DEAD';

CREATE TABLE inbox_events (
    source       text  NOT NULL,
    event_id     text  NOT NULL,
    payload      jsonb NOT NULL,
    payload_hash text  NOT NULL,
    status       text  NOT NULL DEFAULT 'RECEIVED' CHECK (status IN ('RECEIVED', 'PROCESSED', 'NEEDS_REVIEW')),
    attempts     int   NOT NULL DEFAULT 0,
    last_error   text,
    received_at  timestamptz NOT NULL,
    processed_at timestamptz,
    CONSTRAINT uq_inbox PRIMARY KEY (source, event_id)
);
CREATE INDEX ON inbox_events (received_at) WHERE status = 'RECEIVED';

-- 고객에게 보낸 안내의 내용과 시점(R06-06)
CREATE TABLE notifications (
    id               uuid PRIMARY KEY,
    event_id         uuid NOT NULL UNIQUE REFERENCES outbox_events,
    customer_id      uuid NOT NULL,
    channel          text NOT NULL,
    template_version text NOT NULL,
    content          text NOT NULL,
    sent_at          timestamptz NOT NULL
);
CREATE INDEX ON notifications (customer_id, sent_at);
