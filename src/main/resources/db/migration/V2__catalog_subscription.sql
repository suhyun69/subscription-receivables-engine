-- 요금제, 정책 (catalog)
CREATE TABLE plans (
    id            uuid PRIMARY KEY,
    code          text        NOT NULL UNIQUE,
    name          text        NOT NULL,
    service_terms text        NOT NULL,
    sales_status  text        NOT NULL CHECK (sales_status IN ('PREPARING', 'ON_SALE', 'STOPPED')),
    created_at    timestamptz NOT NULL
);

CREATE TABLE plan_versions (
    id               uuid PRIMARY KEY,
    plan_id          uuid   NOT NULL REFERENCES plans,
    version_no       int    NOT NULL CHECK (version_no > 0),
    price            bigint NOT NULL CHECK (price >= 0),
    billing_interval text   NOT NULL CHECK (billing_interval = 'MONTHLY'),
    audience         text   NOT NULL CHECK (audience IN ('NEW_SUBSCRIBERS', 'ALL_SUBSCRIBERS')),
    effective_from   date   NOT NULL,
    status           text   NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED')),
    published_at     timestamptz,
    published_by     text,
    created_at       timestamptz NOT NULL,
    UNIQUE (plan_id, version_no),
    CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL AND published_by IS NOT NULL))
);

CREATE TABLE policy_versions (
    id             uuid PRIMARY KEY,
    family         text  NOT NULL CHECK (family IN ('BILLING', 'DISCOUNT', 'DUNNING')),
    code           text  NOT NULL,
    version_no     int   NOT NULL CHECK (version_no > 0),
    config         jsonb NOT NULL,
    effective_from date  NOT NULL,
    status         text  NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED')),
    published_at   timestamptz,
    published_by   text,
    created_at     timestamptz NOT NULL,
    UNIQUE (family, code, version_no),
    CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL AND published_by IS NOT NULL))
);

-- 발행한 버전은 고칠 수 없다(R01-07, Q31).
CREATE FUNCTION reject_published_version_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '발행한 버전은 고칠 수 없다: %', OLD.id USING ERRCODE = 'restrict_violation';
END $$;
CREATE TRIGGER published_is_final BEFORE UPDATE OR DELETE ON plan_versions
    FOR EACH ROW WHEN (OLD.status = 'PUBLISHED') EXECUTE FUNCTION reject_published_version_change();
CREATE TRIGGER published_is_final BEFORE UPDATE OR DELETE ON policy_versions
    FOR EACH ROW WHEN (OLD.status = 'PUBLISHED') EXECUTE FUNCTION reject_published_version_change();

-- 구독 계약 (subscription)
CREATE TABLE subscriptions (
    id                 uuid PRIMARY KEY,
    customer_id        uuid     NOT NULL,
    status             text     NOT NULL CHECK (status IN ('PENDING', 'ACTIVE', 'PAUSED', 'SUSPENDED', 'CANCELLED')),
    suspended_for      text     CHECK (suspended_for IN ('ARREARS', 'OPERATOR')),
    joined_on          date     NOT NULL,
    anchor_day         smallint NOT NULL CHECK (anchor_day BETWEEN 1 AND 31),
    next_cycle_number  int      NOT NULL CHECK (next_cycle_number > 0),
    next_service_start date     NOT NULL,  -- 다음 미확정 회차가 시작하는 날
    created_at         timestamptz NOT NULL,
    version            bigint   NOT NULL,
    UNIQUE (id, customer_id),
    CHECK ((status = 'SUSPENDED') = (suspended_for IS NOT NULL))
);
CREATE INDEX ON subscriptions (customer_id);
CREATE INDEX ON subscriptions (next_service_start) WHERE status = 'ACTIVE';

-- 해지된 구독은 되살아나지 않는다(R01-05).
CREATE FUNCTION reject_cancelled_subscription_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '해지된 구독의 상태는 바꿀 수 없다: %', OLD.id USING ERRCODE = 'restrict_violation';
END $$;
CREATE TRIGGER cancelled_is_final BEFORE UPDATE OF status ON subscriptions
    FOR EACH ROW WHEN (OLD.status = 'CANCELLED' AND NEW.status <> 'CANCELLED')
    EXECUTE FUNCTION reject_cancelled_subscription_change();

-- 고객이 확인한 변경(R01-04, R01-06). HELD는 예상 결과가 달라져 담당자를 기다리는 상태다(Q30).
CREATE TABLE scheduled_changes (
    id                   uuid PRIMARY KEY,
    subscription_id      uuid  NOT NULL REFERENCES subscriptions,
    type                 text  NOT NULL
        CHECK (type IN ('PLAN', 'ANCHOR_DAY', 'PAUSE', 'RESUME', 'CANCEL')),
    timing               text  NOT NULL CHECK (timing IN ('IMMEDIATE', 'NEXT_CYCLE')),
    target               jsonb NOT NULL,
    effective_date       date  NOT NULL,
    status               text  NOT NULL CHECK (status IN ('SCHEDULED', 'HELD', 'APPLIED', 'WITHDRAWN')),
    preview              jsonb NOT NULL,
    preview_digest       text  NOT NULL,
    reason               text  NOT NULL,
    requested_by         text  NOT NULL,
    consent_ref          text,
    held_reason          text,
    applied_operation_id uuid REFERENCES financial_operations,
    applied_at           timestamptz,
    created_at           timestamptz NOT NULL,
    CHECK ((status = 'APPLIED') = (applied_operation_id IS NOT NULL AND applied_at IS NOT NULL)),
    CHECK (status <> 'HELD' OR held_reason IS NOT NULL)
);
CREATE UNIQUE INDEX uq_open_change ON scheduled_changes (subscription_id, type) WHERE status IN ('SCHEDULED', 'HELD');
CREATE INDEX ON scheduled_changes (status, effective_date);

-- 취소했거나 적용한 예약은 끝난 것이다(R01-04).
CREATE FUNCTION reject_finished_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '끝난 예약 변경은 바꿀 수 없다: %', OLD.id USING ERRCODE = 'restrict_violation';
END $$;
CREATE TRIGGER finished_is_final BEFORE UPDATE ON scheduled_changes
    FOR EACH ROW WHEN (OLD.status IN ('APPLIED', 'WITHDRAWN')) EXECUTE FUNCTION reject_finished_change();

-- 계약 조건의 이력. effective_from이 지난 것 중 seq가 가장 큰 것이 유효하다.
CREATE TABLE subscription_terms (
    id                 uuid PRIMARY KEY,
    subscription_id    uuid NOT NULL REFERENCES subscriptions,
    seq                int  NOT NULL CHECK (seq > 0),
    plan_version_id    uuid NOT NULL REFERENCES plan_versions,
    billing_policy_id  uuid NOT NULL REFERENCES policy_versions,
    discount_policy_id uuid REFERENCES policy_versions,
    dunning_policy_id  uuid NOT NULL REFERENCES policy_versions,
    effective_from     date NOT NULL,
    change_id          uuid UNIQUE REFERENCES scheduled_changes,
    operation_id       uuid NOT NULL REFERENCES financial_operations,
    created_at         timestamptz NOT NULL,
    UNIQUE (subscription_id, seq)
);

-- 이용 가능 여부의 이력. 구독 상태와 따로 둔다(PRD §7).
CREATE TABLE entitlement_history (
    id              uuid PRIMARY KEY,
    subscription_id uuid    NOT NULL REFERENCES subscriptions,
    allowed         boolean NOT NULL,
    effective_from  date    NOT NULL,
    reason          text    NOT NULL,
    operation_id    uuid    NOT NULL REFERENCES financial_operations,
    recorded_at     timestamptz NOT NULL
);
CREATE INDEX ON entitlement_history (subscription_id, recorded_at);
