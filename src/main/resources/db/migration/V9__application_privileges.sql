-- 애플리케이션 계정의 권한. DELETE는 아무 데도 주지 않고, UPDATE는 아래에 적은 열에만 준다.
-- 여기에 없는 테이블과 열은 추가만 할 수 있다(R08-02, R07-01).
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA public TO ${app_role};
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ${app_role};
REVOKE INSERT ON flyway_schema_history, posting_gate, external_request_gate FROM ${app_role};

GRANT UPDATE (locked_at) ON customer_locks TO ${app_role};
GRANT UPDATE (result) ON idempotency_records TO ${app_role};
GRANT UPDATE (status, decided_by, decided_at, decision_reason, executed_operation_id) ON approval_requests TO ${app_role};
GRANT UPDATE (closed_through) ON posting_gate TO ${app_role};
GRANT UPDATE (enabled, recovery_epoch, reconciled_epoch, changed_by, changed_at) ON external_request_gate TO ${app_role};

GRANT UPDATE (name, service_terms, sales_status) ON plans TO ${app_role};
GRANT UPDATE (price, audience, effective_from, status, published_at, published_by) ON plan_versions TO ${app_role};
GRANT UPDATE (config, effective_from, status, published_at, published_by) ON policy_versions TO ${app_role};
GRANT UPDATE (status, suspended_for, anchor_day, next_cycle_number, next_service_start, version) ON subscriptions TO ${app_role};
GRANT UPDATE (status, held_reason, preview, preview_digest, consent_ref, applied_operation_id, applied_at)
    ON scheduled_changes TO ${app_role};

GRANT UPDATE (kind, service_start, service_end, reference_start, reference_end, billing_date, due_date, collection_date,
    status, term_id, discount_ordinal, finalized_on, version) ON billing_cycles TO ${app_role};

GRANT UPDATE (due_date, disputed, principal, allocated, written_off, balance, last_seq, last_movement_at)
    ON receivables TO ${app_role};
GRANT UPDATE (customer_id, returned, allocated, reserved, last_seq) ON receipts TO ${app_role};

GRANT UPDATE (status) ON payment_methods TO ${app_role};
GRANT UPDATE (initial_collection_date, next_attempt_on, attempts_sent, status, stop_reason) ON collection_cases TO ${app_role};
GRANT UPDATE (status, failure_class, provider_txn_id, receipt_id, dispatched_at, resolved_at)
    ON payment_attempts TO ${app_role};
GRANT UPDATE (status, provider_txn_id, dispatched_at, resolved_at, failure_reason) ON refunds TO ${app_role};

GRANT UPDATE (status, attempts, next_attempt_at, leased_until, last_error, finished_at, handled_by, handled_reason)
    ON deliveries TO ${app_role};
GRANT UPDATE (status, attempts, last_error, processed_at) ON inbox_events TO ${app_role};

GRANT UPDATE (result) ON external_transactions TO ${app_role};
GRANT UPDATE (categories, status, owner, cause, resolution, closed_at) ON reconciliation_cases TO ${app_role};
