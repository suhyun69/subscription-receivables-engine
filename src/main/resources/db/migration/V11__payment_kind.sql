-- 결제 시도의 종류와 수단 변경을 기다리던 회수의 이용정지 (payment)

-- 종류는 만들 때 정하고 바꾸지 않는다. INSERT 권한은 V9에서 테이블 전체에 주었고, 고칠 권한은 주지 않는다.
ALTER TABLE payment_attempts ADD COLUMN kind text NOT NULL DEFAULT 'AUTOMATIC'
    CHECK (kind IN ('AUTOMATIC', 'DIRECT', 'RECOVERED'));

-- 복원으로 시도와 결제수단이 함께 사라질 수 있다. 결제사에서 승인을 확인해 다시 등록한 시도만 수단을 비워 둔다(Q48).
ALTER TABLE payment_attempts ALTER COLUMN payment_method_id DROP NOT NULL;
ALTER TABLE payment_attempts ADD CONSTRAINT ck_recovered_attempt CHECK (CASE
    WHEN kind = 'RECOVERED' THEN status = 'SUCCEEDED'
    ELSE payment_method_id IS NOT NULL END);

-- 이용정지를 이미 판단한 마지막 재시도일(Q46). 회수를 다시 시작해 마지막 재시도일이 바뀌면 새로 판단한다.
ALTER TABLE collection_cases ADD COLUMN method_wait_ended_on date;
GRANT UPDATE (method_wait_ended_on) ON collection_cases TO ${app_role};
