# 구독 청구 및 채권 관리 서비스 기술설계서 (TDD)

**Subscription Billing & Receivables Engine — Technical Design Document**  
**버전:** v0.3 | **작성일:** 2026-12-24 | **상태:** 개발 착수용 설계 초안 (정책 승인 전)

- 기준 문서: subscription-receivables-prd-v0.2.md (PRD v0.2)
- 최초 작성 때 기준으로 삼은 PRD v0.1의 식별자: libfile_cb5976166f4c819194ac519fd06524cb
- 범위: PRD P0 및 P0 기본 확인·목록. P1은 확장 경계와 데이터 보존을 설계한다.
- 기술 선택(설계 제안): Java 21, Spring Boot, PostgreSQL, 단일 Git 저장소, Modular Monolith. 외부 결제는 어댑터로 분리한다. 특정 제품 버전 및 PG 계약은 미확정이다.
- 본 문서는 구현 코드나 검증 완료 결과가 아닌 계약·제약·트랜잭션·테스트 설계다. 법적 지급 의무, 세금, 회계 인식은 실제 사업 정책으로 확정해야 한다.

## 변경 이력

**v0.3 (2026-12-24)**: 확정한 추가 청구의 납부기한과 공통 계약(DB 스키마, 모듈 인터페이스)에 맞췄다. 테이블의 정확한 열과 제약은 `src/main/resources/db/migration/`이 기준이다. 그 밖의 확정 정책은 `docs/requirements.md`를 따르며, 이 문서의 `PROPOSED`·`OPEN` 표시는 고친 곳 외에는 작성 당시의 것이다.

| 바뀐 것 | 위치 |
| --- | --- |
| 기한이 지난 회차에 추가 청구할 때의 납부기한 | DEC-11, TD-04, TD-06, TD-08, T-04 |
| `payment_orders`와 `dunning_cases`를 `collection_cases` 하나로 합침 | TD-01, TD-03, TD-11, TD-13 |
| 회수가 끝난 채권에 추가 청구가 생기면 남은 횟수 안에서 자동결제 재예약 | DEC-08, TD-11, TD-12, T-08 |
| 보류된 예약 변경을 다시 확인받아 적용 | TD-04, TD-05, T-03 |
| 자동결제 예정일은 납부기한까지만 변경 | TD-06, T-02 |
| 저장 시각을 고객 락을 잡은 뒤에 정하고, 과거 조회는 진행 중인 거래가 끝난 뒤에 답함 | TD-03, TD-09 |
| 충당의 기록 순번(`allocations.seq`) | TD-03 |
| 완납과 재개는 거래마다 한 번만 알림 | TD-15 |
| 재발행 뒤 남은 횟수 안에서 자동결제 재예약 | DEC-08, TD-08, TD-11, TD-12, T-08 |
| 감액·취소로 미수가 없어지면 미납 정지 해제, 상각은 담당자가 판단 | DEC-08, TD-05, T-12 |
| 충당 취소로 되살아난 미수는 담당자가 처리 | TD-10 |
| 상각은 고객에게 알리지 않고, 이벤트의 금액 이름을 통일 | TD-09, TD-15 |
| 감액의 정정과 운영자의 추가 청구, 그 뒤의 납부기한과 자동결제 | DEC-08, DEC-11, TD-08, TD-09, TD-11, T-13 |
| 결제사를 거치지 않은 수납의 환불, 잘못 등록한 입금의 수납 취소와 재등록 | DEC-10, TD-03, TD-10, TD-13, TD-14, INV-07 |
| 카드 만료로 멈춘 회수의 이용정지, 고객 직접 납부는 재시도 횟수에서 제외 | DEC-08, TD-05, TD-11, TD-12, T-08, T-12 |
| 복원으로 사라진 카드 결제의 확인과 수납 등록 | TD-11, TD-14, TD-16, TD-17, T-07 |
| 반영하지 못한 차지백의 승인 처리, 실패로 확정한 환불의 늦은 성공 | DEC-10, TD-10, TD-14, T-11 |
| 충당의 귀속일은 입금일과 채권 발생일 중 늦은 날 | DEC-14, TD-09, TD-10, T-14 |
| 다시 충당과 충당 취소의 귀속일, 채권까지 사라진 결제의 등록 | DEC-14, TD-09, TD-10, TD-11, TD-17, T-07, T-14 |
| 담당자로 거르는 조회는 다음 출시 | TD-16 |
| 보류된 예약 변경의 미리보기와 재확인 API | TD-14 |
| 연체 안내의 중복 방지 기준 | TD-12 |
| 채권 인식 정책을 정책 종류에서 뺌 | TD-02, TD-03, TD-04, TD-08, INV-11 |
| 환불 요청(`refunds`)의 소유를 finance로 옮기고 확인된 반환은 `receipt_returns`에 기록 | TD-01, TD-03 |
| 이벤트와 첫 전달 기록을 거래 실행기가 저장 | TD-01, TD-03, TD-15 |
| 건너뛴 기간은 회차로 만들지 않음 | TD-06, TD-07 |
| 락 순서, 요청 번호의 범위, 승인의 무효 처리, DB 계정 권한, 복구 번호 | TD-13, TD-14, TD-17 |

## 0. 요구사항 추적 방식

각 구현 설계 절(TD-01~17)의 시작에 **PRD 매칭 코멘트**를 요구사항별 한 줄로 기록한다. 기획서 원문을 그대로 인용하고, 해당 절의 모든 직접 연결을 부록 A와 양방향으로 동일하게 유지한다. 데이터 모델 명세의 PRD 매칭 열과 코드 주석에 나타난 연결도 포함한다. TD-18은 구현 설계가 아니라 검증 계획으로, 부록 A의 기술 테스트(T-xx) 열을 통해 별도로 추적한다. PRD 절 번호 및 UAT 시나리오는 범위 근거로 구별한다. 예: `[PRD:R03-04]`는 PRD의 상세 요구사항 ID이며 인용문은 해당 문서의 원문이다. `TD-xx`는 이 문서의 설계 ID, `INV-xx`는 불변식, `T-xx`는 기술 테스트 ID다. 문서 말미 RTM(Requirements Traceability Matrix)에 상세 요구사항 67개의 원문과 담당 설계·시험을 역방향으로 매핑한다.

- **REQUIRED**: PRD가 요구하는 기능 또는 반드시 지켜야 하는 제약.
- **PROPOSED**: 개발 가능한 구체적 설계안. 정책 승인 후 기준으로 사용.
- **OPEN**: 업무/계약/PG 담당자가 확정해야 하는 사항. 운영환경에서 임의 기본값으로 지급 의무를 생성하지 않는다.
- 주석의 매칭은 설계의 근거를 의미하며, PM이 기술 선택 자체를 요구했다는 의미는 아니다.

---

## TD-01. 전체 아키텍처와 모듈 경계

> **PRD 매칭 코멘트 (TD-01, 직접 연결 3개):**
> - [PRD:R01-01] “운영자는 요금제 명칭, 서비스 제공 조건, 가격, 과금 주기를 등록하고 판매 상태를 관리할 수 있다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.” — 설계 근거: 도메인별 쓰기 소유권 및 조회 책임을 분리하여 상태 간 혼동을 방지한다.
> - [PRD:R06-04] “구독 변경, 청구 확정, 결제 결과, 수납, 채권 조정, 완납, 연체 등 업무 결과를 필요한 외부 시스템으로 전달한다.”
>
> **범위 근거:** PRD §10.1(MVP 범위).

### 1.1 컴포넌트 구성

```mermaid
flowchart TB
    Admin[운영자 Console] --> API[REST API]
    Customer[고객 UI] --> API
    API --> Cat[Catalog and Policy]
    API --> Sub[Subscription]
    API --> Bill[Billing]
    API --> AR[Receivables]
    API --> Receipt[Receipt and Allocation]
    API --> Query[Query and Reporting]
    Sub --> Bill
    Cat --> Sub
    Cat --> Bill
    Bill --> AR
    AR --> Fin[Finance Operation / Subledger]
    Receipt --> Fin
    AR --> Pay[Payment and Dunning]
    Pay --> Receipt
    Fin --> DB[(PostgreSQL)]
    Cat --> DB
    Sub --> DB
    Bill --> DB
    Pay --> DB
    Query --> DB
    Job[Scheduler and Workers] --> Bill
    Job --> Pay
    Job --> Outbox[Outbox Dispatcher]
    Pay --> PG[Payment Provider Adapter]
    PG --> Inbox[Webhook Inbox]
    Inbox --> Pay
    Outbox --> ERP[ERP / Notification / Entitlement]
    Bank[Bank Statement] --> Recon[Reconciliation]
    Recon --> Receipt
    Recon --> Query
```

### 1.2 책임과 소유권

| 모듈 | 쓰기 소유 데이터 | 외부에 제공하는 기능 |
| --- | --- | --- |
| catalog | plans, plan_versions, policy_versions | 요금제 등록·발행·조회, 정책 발행 |
| subscription | subscriptions, subscription_terms, scheduled_changes, entitlement_history | 고객 계약, 상태/유효기간 변경 |
| billing | billing_cycles, invoices, invoice_lines, pricing_snapshots, plan_change_settlements | 스케줄 계산, 청구 확정, 조정 문서 |
| receivables | receivables, receivable_movements, close_periods, posting_gate | 채권 개시, 조정·상각, 잔액 |
| collections | receipts, allocations, receipt_movements, receipt_returns | 수납 확인, 충당, 취소, 확인된 반환 기록 |
| payment | collection_cases, payment_attempts, payment_methods | 실제 결제 및 미수 회수 요청 |
| finance | financial_operations, idempotency_records, audit_logs, approval_requests, customer_locks, external_request_gate, refunds | 복합 금액 거래의 트랜잭션 조율, 승인, 환불 요청, 외부 요청 차단 |
| integration | outbox_events, inbox_events, deliveries, notifications | 외부 이벤트 수신/전달/재전송. outbox_events와 deliveries의 첫 행은 finance의 거래 실행기가 업무 거래와 함께 넣는다 |
| reconciliation | external_transactions, reconciliation_cases | 외부 금융 자료 대조, 차이 업무 처리 |
| reporting | 조회 모델·집계 뷰 (쓰기 원본 아님) | 운영 목록, 기준일 잔액, 지표 |

- 내부 호출은 각 모듈의 application port를 사용한다. 모듈이 다른 모듈의 테이블을 직접 UPDATE하지 않는다. 금융 복합 거래는 finance application service가 하나의 DB 트랜잭션으로 소유 모듈 명령을 조율한다.
- API, scheduler, webhook ingress, worker를 같은 코드베이스에 둔 뒤 운영 프로세스는 필요 시 API/worker로 분리한다. 처음부터 MSA/Kafka를 강제하지 않는다.
- 패키지 구조: `com.example.subscription.{catalog,subscription,billing,receivables,collections,payment,finance,integration,reconciliation,reporting}.{domain,application,adapter}`. domain은 계산 및 상태 전이, application은 권한·트랜잭션·오케스트레이션, adapter는 REST/DB/PG/외부 시스템을 책임진다.
- DB 한 개를 사용하는 이유는 청구 확정·채권 생성, 수납·충당·잔액 변경의 원자성 확보가 우선이기 때문이다. 단점은 DB 의존성 및 고객 단위 직렬화 비용이다. 별도 서비스 분리 시 이 보장에 대한 대체 프로토콜을 먼저 설계한다.

## TD-02. 정책 결정 및 구현 가정 (Decision Register)

> **PRD 매칭 코멘트 (TD-02, 직접 연결 2개):**
> - [PRD:R02-07] “원 단위 반올림, 할인액 상한, 세금 적용 기준 등 금액 계산 원칙을 명시한다.”
> - [PRD:R04-02] “재시도 횟수·간격·중단 사유와 결제수단 변경 필요 여부를 회수 정책으로 관리한다.”
>
> **범위 근거:** PRD §3 “채권 발생은 고객의 지급 의무가 확정된 경우에 한하며, 단순 갱신 예정 또는 미갱신으로 서비스가 시작되지 않는 경우는 구별한다.” / §6 “아래 항목은 기획 검토를 위한 권장 기본안이다.” / §13 출시 전 의사결정 사항.

| 결정 ID | 구현용 기본안 (PROPOSED) | 상태/운영 제약 |
| --- | --- | --- |
| DEC-01 | KRW 월 정액, 선불 청구; 명시적 계약상의 지급 의무가 회차 시작 시 확정되는 테스트 상품을 기본 MVP로 구현 | OPEN. 실제 약정과 동일한 인식 규칙 승인 전 운영 발행 차단 |
| DEC-02 | 가입시 최초 anchor_day(1~31)을 유지, 월말 clamp, Asia/Seoul 영업일 | PROPOSED; 실제 서비스 시간대 확인 |
| DEC-03 | 이용기간 [start, end), 납부기한은 날짜 포함, 연체는 다음 현지 날짜부터 | PROPOSED |
| DEC-04 | 기본 다음 미확정 회차 변경. 즉시 변경은 승인·preview 후 기존 기간의 조정; 기준일 변경은 stub period 사용 | PROPOSED |
| DEC-05 | 실제 회차 일수, 기존 순요금 기준 잔여분 차감, 신규 순요금 기준 잔여분 청구, 각각 원 단위 HALF_UP | PROPOSED |
| DEC-06 | 정률 후 정액, 각각 원 단위 HALF_UP, 하한 0; 최초 N개 실제 확정 회차(0원 회차 포함), 정지로 건너뛴 회차 제외; 결제 성공 여부 무관 | PROPOSED, §6 할인 정책 승인 필요 |
| DEC-07 | 일시정지/해지는 기본 다음 경계부터 적용. 재개는 재개일을 새 anchor로 설정. 즉시 해지는 정책 승인 시 별도 차감 | PROPOSED |
| DEC-08 | 최초 결제 후 D+1, +3, +7 재시도(원래 최초 결제 예정일 기준, 예시); 카드 만료 재시도 중지·수단 변경, 미확인은 조회만. 끝난 회수에 추가 청구가 생기면 남은 횟수 안에서 다시 시작(requirements.md Q34). 재발행(Q37), 감액 정정과 운영자의 추가 청구(Q42)도 같음. 감액·취소로 미수가 없어지면 미납 정지를 풀고, 상각이면 담당자가 판단(Q38). 수단 변경을 기다리며 멈춘 회수도 마지막 재시도일이 지나면 이용정지(Q46). 고객이 직접 낸 결제는 횟수에서 제외(Q47) | OPEN: 간격, 최대 횟수, 이용정지/해지 조건 |
| DEC-09 | 본인 명시 충당 대상 우선; 자동 카드 성공은 요청 대상만 충당하고 과납은 잔액으로 보존; 미지정 은행 입금은 검토 후 오래된 납부기한 순 | PROPOSED |
| DEC-10 | 조정·상각·환불·수납 취소, 반영하지 못한 차지백의 처리(requirements.md Q49)의 maker-checker 승인, 한도는 설정. 확정 금액 과거 수정 금지 | OPEN: 역할/금액 한도 |
| DEC-11 | 최초 출시에서는 회차당 채권 하나 및 납부기한 하나. 현재 회차의 추가 청구는 그 회차의 납부기한을 따른다. 기한이 이미 지났으면 추가 청구 직전의 미수잔액이 0원일 때만 추가 청구일 7일 뒤로 늦추고, 미수가 남았으면 기존 기한을 유지한다. 다음 회차 합산은 그 회차에 귀속 | 확정 (requirements.md Q12, Q33). 감액 정정과 운영자의 추가 청구도 같다(Q42). 채권을 나누지 않는다 |
| DEC-12 | 정책/가격 버전은 발행 후 불변, 운영 UI는 미리 정의된 옵션과 유효 값만 설정 | PROPOSED |
| DEC-13 | 원화 요금은 테스트에서 세금 포함 총액으로 취급하고 순세액 분해는 적용하지 않음 | OPEN: 실제 세금·세금계산서 정책 승인 전 운영 청구 차단 |
| DEC-14 | 기간 마감 이후 금융 정정은 다음 열린 귀속일에 기록; 원 거래 발생일·실제 처리일 보존. 충당은 입금일과 채권 발생일(추가 청구일 포함) 중 늦은 날에 귀속하고, 충당 취소는 원래 충당보다 앞서지 않음. 반환은 그 돈이 미충당이 된 날보다 앞서지 않음(requirements.md Q50, Q53~Q55, Q59) | OPEN: 회계 마감과 소급 규칙 |

**채권 인식:** MVP는 회차가 시작될 때 지급 의무가 확정되는 상품만 지원한다. 선택할 값이 하나뿐이라 인식 정책을 정책 종류나 계약 필드로 두지 않는다. 갱신 결제가 선행되어야 이용이 시작되는 조건부 상품(`PAY_TO_ACTIVATE`)은 등록할 수 없으며, 그런 상품의 예정 청구·결제 실패는 채권 및 연체를 만들지 않아야 한다. 향후 지원할 때는 인식 정책을 정책 종류로 추가하고, 납부 확인 후 약정 확정·청구 발행·충당을 한 번으로 연결한다. PG 결제 성공 자체가 모든 계약의 법적 채권 발생 근거라고 가정하지 않는다.

## TD-03. 공통 값 객체와 데이터 모델

> **PRD 매칭 코멘트 (TD-03, 직접 연결 55개):**
> - [PRD:R01-01] “운영자는 요금제 명칭, 서비스 제공 조건, 가격, 과금 주기를 등록하고 판매 상태를 관리할 수 있다.” — 데이터 모델: `plans`
> - [PRD:R01-02] “신규 요금제 등록 및 가격 변경 시 적용 시작일과 적용 대상(신규/기존 구독자)을 선택하거나 확인할 수 있다.” — 데이터 모델: `plan_versions`, `subscription_terms`
> - [PRD:R01-03] “고객별로 가입일, 요금제, 과금 주기, 청구 기준일, 할인 조건 및 구독 상태를 관리한다.” — 데이터 모델: `subscriptions`
> - [PRD:R01-04] “구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다.” — 데이터 모델: `scheduled_changes`, `subscription_terms`
> - [PRD:R01-05] “운영자는 일시정지, 재개, 해지 등 상태 변경을 수행하고 결과를 확인할 수 있다.” — 데이터 모델: `subscriptions`
> - [PRD:R01-06] “금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다.” — 데이터 모델: `scheduled_changes`
> - [PRD:R01-07] “과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다.” — 데이터 모델: `plan_versions`, `pricing_snapshots`, `subscription_terms`
> - [PRD:R01-08] “변경 전후 조건, 적용일, 처리일, 처리자, 변경 사유를 확인할 수 있다.” — 데이터 모델: `audit_logs`, `scheduled_changes`
> - [PRD:R02-01] “이용 시작일·종료일, 청구일, 납부기한, 자동결제 예정일, 실제 납부일을 구분하여 표시한다.” — 데이터 모델: `billing_cycles`
> - [PRD:R02-02] “가입 기준일, 과금 주기, 월말, 윤년, 일시정지 및 재개 조건을 반영하여 다음 청구일을 산정한다.” — 데이터 모델: `billing_cycles`, `policy_versions`
> - [PRD:R02-04] “중도 가입·해지·일시정지 및 요금제 변경의 일할 계산 여부와 계산 기준을 일관되게 적용한다.” — 데이터 모델: `invoice_lines`
> - [PRD:R02-05] “요금제 변경에 따른 추가 청구, 차감 또는 다음 회차 반영액을 명확히 구분한다.” — 데이터 모델: `invoice_lines`
> - [PRD:R02-06] “정액 할인, 정률 할인, 할인 기간, 할인 적용 순서와 중복 할인 가능 여부를 관리한다.” — 데이터 모델: `invoice_lines`, `policy_versions`
> - [PRD:R02-07] “원 단위 반올림, 할인액 상한, 세금 적용 기준 등 금액 계산 원칙을 명시한다.” — 데이터 모델: `invoice_lines`, `policy_versions`
> - [PRD:R02-08] “고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다.” — 데이터 모델: `invoices`, `pricing_snapshots`
> - [PRD:R02-09] “청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다.” — 데이터 모델: `invoices`
> - [PRD:R03-01] “동일한 구독의 청구 회차를 유일하게 식별한다. 날짜 변경만으로 별도 회차가 생성되지는 않는다.” — 데이터 모델: `billing_cycles`, `idempotency_records`
> - [PRD:R03-02] “동일 회차의 원본 청구는 중복 확정하지 않는다. 적법한 추가 청구·차감·재발행은 기존 청구와 구분한다.” — 데이터 모델: `invoices`, `receivables`
> - [PRD:R03-03] “기존 회차의 결제 재시도와 다음 회차의 신규 청구를 구분한다. 재시도로 새 채권을 발생시키지 않는다.” — 데이터 모델: `collection_cases`
> - [PRD:R03-04] “결제 결과 미확인 상태에서는 실제 승인 여부를 확인한 뒤 후속 결제를 결정한다.” — 데이터 모델: `payment_attempts`
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.” — 데이터 모델: `idempotency_records`, `inbox_events`, `payment_attempts`
> - [PRD:R03-06] “취소 및 재발행이 필요한 경우 원본, 취소 사유, 대체 청구 간 관계를 확인할 수 있다.” — 데이터 모델: `invoices`
> - [PRD:R03-07] “자동결제와 수기 수납이 경합하여 실제 과납이 발생하면 초과 수납금을 별도 보존하고 정리하도록 안내한다.” — 데이터 모델: `customer_locks`
> - [PRD:R04-01] “결제 실패, 승인 여부 미확인, 일시적 오류, 카드 만료, 한도 초과 등 원인에 따라 후속 업무를 구분한다.” — 데이터 모델: `payment_attempts`
> - [PRD:R04-02] “재시도 횟수·간격·중단 사유와 결제수단 변경 필요 여부를 회수 정책으로 관리한다.” — 데이터 모델: `collection_cases`, `policy_versions`
> - [PRD:R04-03] “재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다.” — 데이터 모델: `collection_cases`
> - [PRD:R04-04] “고객에게 실패 사실과 납부 또는 결제수단 변경 방법을 안내한다.” — 데이터 모델: `notifications`, `payment_methods`
> - [PRD:R04-06] “재시도 종료 후 이용정지 또는 해지 여부를 정책에 따라 처리하고 이미 확정된 채권은 별도로 관리한다.” — 데이터 모델: `entitlement_history`
> - [PRD:R04-07] “완납, 청구 취소, 재시도 정책 중단 등 사유가 발생하면 불필요한 추가 결제 요청을 중단한다.” — 데이터 모델: `collection_cases`
> - [PRD:R05-01] “자동결제, 계좌입금, 기타 인정되는 납부 내역을 수납 거래로 관리한다.” — 데이터 모델: `receipts`
> - [PRD:R05-02] “입금일, 입금자, 거래 식별 정보, 실수납액, 수납수단 및 증빙을 확인한다.” — 데이터 모델: `receipts`
> - [PRD:R05-03] “수납 담당자는 확인된 입금을 특정 청구 또는 채권에 수기로 충당하고 처리자·사유를 기록한다.” — 데이터 모델: `allocations`
> - [PRD:R05-04] “한 채권에 여러 수납 거래를 충당하는 부분 수납을 지원한다.” — 데이터 모델: `allocations`
> - [PRD:R05-05] “한 입금으로 여러 채권을 회수할 경우 충당 금액과 충당 순서를 확인한다.” — 데이터 모델: `allocations`
> - [PRD:R05-06] “고객 일치 여부가 불명확한 입금 또는 과납액은 미충당 수납금으로 관리한다.” — 데이터 모델: `receipt_movements`, `receipts`
> - [PRD:R05-07] “잘못 충당한 수납 내역은 사유를 기록하여 취소 또는 재충당할 수 있다.” — 데이터 모델: `allocations`, `receipt_movements`
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.” — 데이터 모델: `entitlement_history`
> - [PRD:R06-03] “주요 조건 및 거래 변경 시 변경 전후 값, 적용 시점, 처리자, 사유 및 승인 이력을 보존한다.” — 데이터 모델: `audit_logs`, `financial_operations`
> - [PRD:R06-04] “구독 변경, 청구 확정, 결제 결과, 수납, 채권 조정, 완납, 연체 등 업무 결과를 필요한 외부 시스템으로 전달한다.” — 데이터 모델: `deliveries`, `outbox_events`
> - [PRD:R06-05] “외부 업무 전달이 실패하거나 확인되지 않으면 담당자가 진행 상태와 사유를 확인하고 후속 조치를 수행한다.” — 데이터 모델: `deliveries`, `inbox_events`, `outbox_events`
> - [PRD:R06-06] “고객에게 전달된 청구·납부 안내 내용과 처리 시점을 확인할 수 있다.” — 데이터 모델: `notifications`
> - [PRD:R07-01] “확정 청구 금액은 직접 덮어쓰지 않고 추가 청구 또는 차감 내역으로 정정한다.” — 데이터 모델: `receivable_movements`
> - [PRD:R07-03] “이미 수납한 금액이 있는 경우 청구 차감과 환불 또는 미충당 수납금 전환을 별도로 처리한다.” — 데이터 모델: `refunds`
> - [PRD:R07-04] “결제 취소·환불·차지백 발생 시 기존 수납과 충당에 미치는 영향을 기록한다. 계약상 지급 의무가 남는 경우 채권 회수 상태를 갱신한다.” — 데이터 모델: `receipt_movements`, `receipt_returns`, `refunds`
> - [PRD:R07-06] “잘못된 조정 및 상각의 정정, 상각 후 회수는 기존 거래와 연결하여 처리한다.” — 데이터 모델: `receivable_movements`
> - [PRD:R07-07] “승인 대상 금액 조정·수납 취소·환불·상각은 승인 전후 내역을 구분한다.” — 데이터 모델: `approval_requests`, `financial_operations`, `refunds`
> - [PRD:R08-01] “채권별 최초 발생액, 추가 청구액, 차감액, 유효 충당액, 상각액, 미수잔액을 표시한다.” — 데이터 모델: `receivables`
> - [PRD:R08-02] “각 금액 변동 시점, 거래 유형, 원본 거래 관계, 변동 후 잔액을 조회한다.” — 데이터 모델: `receivable_movements`
> - [PRD:R08-03] “특정 기준일의 채권 잔액 및 거래 내역을 확인한다.” — 데이터 모델: `receivable_movements`
> - [PRD:R08-04] “마감 이후의 정정은 원본 이력을 보존하고 적절한 귀속일과 조정 사유를 확인할 수 있어야 한다.” — 데이터 모델: `close_periods`
> - [PRD:R08-05] “수납 충당액은 확인된 유효 수납금과 회수 가능한 미수잔액을 초과하지 않아야 한다. 초과 금액은 미충당 수납금으로 관리한다.” — 데이터 모델: `customer_locks`, `receivables`
> - [PRD:R09-01] “결제 내역, 은행 입금 내역, 결제 취소·환불 등 외부 자료와 내부 거래를 비교한다.” — 데이터 모델: `external_transactions`
> - [PRD:R09-02] “누락, 중복, 금액 불일치, 시점 차이, 고객 미매칭 등 차이 유형을 확인한다.” — 데이터 모델: `reconciliation_cases`
> - [PRD:R09-03] “대사 차이별 담당자, 원인, 확인 상태, 조치 내역을 관리한다.” — 데이터 모델: `reconciliation_cases`
> - [PRD:R09-04] “카드 승인과 결제사 정산금 입금을 구분한다. 정산 시점·수수료 차이를 고객의 미수금과 혼동하지 않는다.” — 데이터 모델: `external_transactions`

### 3.1 공통 값과 식별자

- `Money(amountMinor: long, currency: KRW)`: 원화 정수 저장. 외부 금액의 통화·소수값·범위 검증, 계산 중 BigDecimal/정수 유리수로 명시적 반올림; double/float 금지. 합산 overflow 방지 및 금액 상한 정책. 외부 포맷은 문자열 또는 안전 정수 표현.
- 모든 식별자 UUID(서버 생성). UUID v7은 정렬 가능성의 선택이지 업무 회차 순서 또는 동시성 보장의 근거가 아니다. `cycle_number`는 구독 내 증가 정수, `entry_seq`는 채권/수납 안에서 증가한다.
- `LocalDate`: 이용기간·기준일·회차 청구 예정일·납부기한·귀속일. `Instant`/DB timestamptz: 실제 외부 거래 발생·수신·처리 시각. `ZoneId`로 날짜 경계를 명시.
- `occurred_at` = 실제 업무/외부 거래 발생 시각, `recorded_at` = 시스템 기록 시각(고객 락을 잡은 뒤에 정하고 한 거래의 모든 기록이 같은 값), `posting_date` = 금액이 귀속되는 영업일, `effective_date` = 계약 상태가 적용되는 일자. 하나의 created_at으로 대체 금지.
- `customer_id`: 고객 소유 관계 검증. 결제수단은 PG token 및 마스킹 표시 정보만 보관. 원 카드번호·보안코드 저장 금지.

### 3.2 리소스 관계

```mermaid
erDiagram
    PLAN ||--o{ PLAN_VERSION : versions
    CUSTOMER ||--o{ SUBSCRIPTION : owns
    SUBSCRIPTION ||--o{ SUBSCRIPTION_TERM : terms
    PLAN_VERSION ||--o{ SUBSCRIPTION_TERM : selected
    SUBSCRIPTION ||--o{ BILLING_CYCLE : cycles
    BILLING_CYCLE ||--o{ INVOICE : documents
    INVOICE ||--|{ INVOICE_LINE : lines
    BILLING_CYCLE ||--o| RECEIVABLE : liability_scope
    RECEIVABLE ||--o{ RECEIVABLE_MOVEMENT : movements
    RECEIVABLE ||--o| COLLECTION_CASE : collection
    COLLECTION_CASE ||--o{ PAYMENT_ATTEMPT : attempts
    PAYMENT_ATTEMPT o|--o{ RECEIPT : confirmed_payment
    RECEIPT ||--o{ ALLOCATION : applies
    RECEIVABLE ||--o{ ALLOCATION : receives
    RECEIPT ||--o{ RECEIPT_MOVEMENT : movements
    RECEIPT ||--o{ REFUND : refund_requests
    RECEIPT ||--o{ RECEIPT_RETURN : returns
    REFUND o|--o| RECEIPT_RETURN : confirmed_refund
    FINANCIAL_OPERATION ||--o{ RECEIVABLE_MOVEMENT : posts
    FINANCIAL_OPERATION ||--o{ RECEIPT_MOVEMENT : posts
```

### 3.3 논리 테이블 명세 (주요 필드)

모든 업무 엔티티의 생성/변경 및 소유 검증에 필요한 ID, 작성 시각, 버전(낙관적 동시성 용도)을 추가한다. 통화 고정 KRW. 확정 문서 및 movement는 append-only이며 상태 또는 조회용 잔액 투영만 갱신 가능하다.

| 테이블 | 주요 필드 / 제약 | PRD 매칭 |
| --- | --- | --- |
| plans | id, code UNIQUE, name, sales_status | R01-01 |
| plan_versions | id, plan_id, version_no, effective_from, price_minor, monthly_interval=1, scope, status; UNIQUE(plan_id,version_no), 발행 후 가격 불변 | R01-02/07 |
| policy_versions | id, family (BILLING, DISCOUNT, DUNNING), version_no, effective_from, validated_config, status, content_hash; family별 발행 규칙 | R02-02/06/07, R04-02 |
| subscriptions | id, customer_id, status, active_term_id, anchor_day, next_cycle_number, version | R01-03/05 |
| subscription_terms | id, subscription_id, plan_version_id, billing_policy_id, discount_policy_id, dunning_policy_id, effective_from, customer_consent_ref, change_id | R01-02/04/07 |
| scheduled_changes | id, subscription_id, type, target_values, effective_date, status, preview_digest, expected_version, reason, actor, consent_ref | R01-04/06/08 |
| entitlement_history | id, subscription_id, cycle_id nullable, allowed_from/to, reason, event_ref | R04-06, R06-01 |
| billing_cycles | id, subscription_id, cycle_number, service_start/end, reference_start/end, billing_date, due_date, collection_date, status, term_id, pricing_version, discount_ordinal nullable | R02-01/02, R03-01 |
| invoices | id, cycle_id, document_no, kind, document_state, amount_minor (부호 규칙 TD-08), root_id, replaces_id, source_operation_id, finalized_at, pricing_snapshot_id | R02-08/09, R03-02/06 |
| invoice_lines | id, invoice_id, line_no, type, signed_amount, pricing_component, source_line_id nullable, quantity_days, denominator_days, description | R02-04/05/06/07 |
| pricing_snapshots | id, input_json, output_json, algorithm_version, input_hash, computed_at; 불변 | R01-07, R02-08 |
| plan_change_settlements | change_id PK, kind (ADD_CHARGE, CREDIT, NEXT_CYCLE), amount, invoice_id nullable, operation_id | R02-05 |
| receivables | id, cycle_id UNIQUE, customer_id, due_date, zero_charge, disputed, principal_net, allocated_net, written_off_net, balance, version, opened_at | R03-02, R08-01/05 |
| financial_operations | id, operation_key UNIQUE, type, actor, reason, correlation_id, approval_id nullable, occurred_at, posting_date, recorded_at | R06-03, R07-07 |
| receivable_movements | id, receivable_id, operation_id, seq, kind, amount_signed, balance_after, ref_document_id, ref_allocation_id, reverses_movement_id, posting_date | R07-01/06, R08-02/03 |
| receipts | id, customer_id nullable, replaces_receipt_id nullable, source, source_account, external_txn_id, gross_amount, returned_amount, allocated_amount, refund_reserved_amount, status, received_at, proof_ref, version | R05-01/02/06 |
| allocations | id, operation_id, receipt_id, receivable_id, signed_amount, reverses_allocation_id nullable, reason, posting_date, recorded_at, seq (기록한 순서) | R05-03/04/05/07 |
| receipt_movements | id, receipt_id, operation_id, seq, kind, amount_signed, available_after, allocation_id, refund_id, reversal_ref, posting_date | R05-06/07, R07-04 |
| payment_attempts | id, receivable_id, attempt_no, amount, provider, payment_method_id, provider_request_key, provider_txn_id nullable, status, failure_class, requested_at, resolved_at | R03-04/05, R04-01 |
| collection_cases | receivable_id PK, dunning_policy_id, status, initial_collection_date, next_attempt_on, attempts_sent, max_attempts, stop_reason | R03-03, R04-02/03/07 |
| payment_methods | id, customer_id, provider, token_ref, masked_display, expires_hint, status | R04-04 |
| refunds | id, receipt_id, amount, provider, provider_request_key, provider_txn_id, status, approval_id UNIQUE, reason, requested_at, dispatched_at, resolved_at | R07-03/04/07 |
| receipt_returns | id, receipt_id, kind (REFUND, CHARGEBACK, CANCELLATION), amount, source, external_txn_id, refund_id nullable, occurred_at; UNIQUE(source,external_txn_id) | R07-04 |
| approval_requests | id, type, customer_id, target_id, proposal, observed_state, requested_by, decided_by, status, reason, decided_at, executed_operation_id UNIQUE | R07-07, §2 |
| audit_logs | id, actor_id, role, action, entity_type/id, before/after_redacted, reason, occurred_at, request_id, approval_id | R01-08, R06-03 |
| close_periods | id, business_date_from/to, status, closed_at, closed_by | R08-04 |
| posting_gate | closed_through (한 행. 이 날짜까지 마감됨) | R08-04 |
| outbox_events | event_id, position, aggregate_type/id, type, schema_version, payload, operation_id, occurred_at | R06-04/05 |
| inbox_events | source, event_id, received_at, payload_hash, payload_ref, processing_status; UNIQUE(source,event_id) | R03-05, R06-05 |
| deliveries | event_id, destination, attempts, status, last_error, next_attempt_at, leased_until, finished_at, handled_by, handled_reason; PK(event_id,destination) | R06-04/05 |
| notifications | id, notice_key UNIQUE, channel, template_version, masked_recipient, content_ref, status, sent_at | R04-04, R06-06 |
| external_transactions | id, source, account, external_txn_id, type, signed_amount, occurred_at, settlement_ref, import_batch_id | R09-01/04 |
| reconciliation_cases | id, category, external_txn_id, internal_ref, amount_diff, owner, status, reason, resolution_ref | R09-02/03 |
| idempotency_records | scope(처리자), key, payload_hash, operation_id, result; PK(scope,key) | R03-01/05 |
| external_request_gate | enabled, recovery_epoch, reconciled_epoch (한 행) | — |
| customer_locks | customer_id PK | R03-07, R08-05 (동시성 보호) |

서브 원장 movement에는 금액 0의 이벤트 대신 업무 이벤트/기록을 사용한다. 단, 0원 확정 회차에는 채권 컨테이너(원본 의무 참조, 잔액 0)를 생성할 수 있으나 양의 채권 발생 거래는 없으며 상태는 ZERO_CHARGE로 표시한다.

## TD-04. 요금제·정책·구독 계약 버전 설계

> **PRD 매칭 코멘트 (TD-04, 직접 연결 11개):**
> - [PRD:R01-01] “운영자는 요금제 명칭, 서비스 제공 조건, 가격, 과금 주기를 등록하고 판매 상태를 관리할 수 있다.”
> - [PRD:R01-02] “신규 요금제 등록 및 가격 변경 시 적용 시작일과 적용 대상(신규/기존 구독자)을 선택하거나 확인할 수 있다.”
> - [PRD:R01-03] “고객별로 가입일, 요금제, 과금 주기, 청구 기준일, 할인 조건 및 구독 상태를 관리한다.” — 설계 근거: subscription_terms에 적용 가격·과금·할인·회수 정책 버전을 연결한다.
> - [PRD:R01-04] “구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다.” — 설계 근거: 변경 예약의 상태 전이, 효력일, preview digest 및 예약 취소 명령을 정의한다.
> - [PRD:R01-06] “금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다.”
> - [PRD:R01-07] “과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다.”
> - [PRD:R01-08] “변경 전후 조건, 적용일, 처리일, 처리자, 변경 사유를 확인할 수 있다.”
> - [PRD:R02-06] “정액 할인, 정률 할인, 할인 기간, 할인 적용 순서와 중복 할인 가능 여부를 관리한다.”
> - [PRD:R02-09] “청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다.”
> - [PRD:R04-02] “재시도 횟수·간격·중단 사유와 결제수단 변경 필요 여부를 회수 정책으로 관리한다.”
> - [PRD:R06-03] “주요 조건 및 거래 변경 시 변경 전후 값, 적용 시점, 처리자, 사유 및 승인 이력을 보존한다.”

- Plan은 상품 정체성, PlanVersion은 판매 조건. 발행 상태는 DRAFT → PUBLISHED → RETIRED; RETIRED는 신규 판매 불가이지 기존 계약 참조 삭제가 아니다.
- 새 가격을 신규 가입자에게만 적용할 때는 새 version을 발행하고 기존 subscription_terms는 그대로 유지한다. 기존 이용자 적용은 대상 고객의 변경 명령을 별도 생성하고, 적용일·고객 동의/고지 증빙·실제 적용 결과를 남긴다. 전 고객을 일괄 UPDATE하는 방식 금지.
- PolicyVersion은 billing, discount, dunning의 family별 버전. JSON 설정은 엄격한 schema(유효한 enum, 최소/최대, 할인 상한, 발행일, 통화)로 검증한다. 임의 스크립트, SQL, 수식 실행 금지. 현재 지원하는 선택지 밖의 정책은 발행할 수 없다.
- SubscriptionTerm은 적용된 정책·요금제 버전의 조합이다. 가장 최근 유효한 term을 조회하되, 예정 청구는 재계산 가능하고 확정 문서는 반드시 사용 당시의 snapshot을 참조한다. 같은 구독의 같은 효력 시점에 상충하는 term 두 개를 확정하지 않는다. 신규 가입용 요금 버전은 동일 판매 범위에서 하나만 유효하도록 발행 시 검증하며 미래 가격은 미리 등록해도 적용일 전에는 선택하지 않는다.
- 미확정 회차의 변경 예약은 `SCHEDULED -> APPLIED | WITHDRAWN | HELD`, `HELD -> SCHEDULED | WITHDRAWN`. 같은 대상·유효일의 상충하는 예약은 거부 또는 기존 예약을 취소한 뒤 대체한다. 예약 자체가 계약 적용 완료는 아니다.
- 미리보기는 예상 이용기간, 금액 line, 적용일, 추가 청구의 납부기한(DEC-11), 정책 버전, subscription/cycle version, 입력 해시를 반환한다. 적용 시 서버가 다시 계산하여 계약 상태·버전·digest 일치 여부를 확인한다. 청구/수납이 사이에 발생해 금액 또는 차감 방식이 달라졌다면 409 PREVIEW_STALE로 새 검토를 요청한다. 오래된 변경 예약은 적용 시점에 재검증하고, 확인한 결과와 다르면 HELD로 두어 담당자 목록에 올린다. HELD는 고객에게 새 예상 결과를 다시 확인받으면 preview와 digest를 바꿔 SCHEDULED로 되돌리고 바로 적용한다(requirements.md Q36). `effective_date`는 바꾸지 않으며, 적용할 때 결과가 또 다르면 다시 HELD가 된다. 다시 확인받지 않은 HELD는 적용하지 않는다.
- 적용 및 취소는 명령 단위 이력에 사용자, 사유, 이전/이후 조건, 효력일과 처리 시각을 남긴다.

## TD-05. 구독 및 서비스 이용권 상태 전이

> **PRD 매칭 코멘트 (TD-05, 직접 연결 5개):**
> - [PRD:R01-03] “고객별로 가입일, 요금제, 과금 주기, 청구 기준일, 할인 조건 및 구독 상태를 관리한다.”
> - [PRD:R01-04] “구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다.”
> - [PRD:R01-05] “운영자는 일시정지, 재개, 해지 등 상태 변경을 수행하고 결과를 확인할 수 있다.”
> - [PRD:R04-06] “재시도 종료 후 이용정지 또는 해지 여부를 정책에 따라 처리하고 이미 확정된 채권은 별도로 관리한다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
>
> **범위 근거:** PRD §7 “해지 예약과 실제 해지는 구분하고, 효력 발생일까지 적용되는 이용 조건을 표시한다.”

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> ACTIVE : activation confirmed
    PENDING --> CANCELLED : cancelled before activation
    ACTIVE --> PAUSED : pause effective
    PAUSED --> ACTIVE : resume effective and eligible
    ACTIVE --> SUSPENDED : restriction effective
    SUSPENDED --> ACTIVE : eligibility restored
    PAUSED --> CANCELLED : cancellation effective
    SUSPENDED --> CANCELLED : cancellation effective
    ACTIVE --> CANCELLED : cancellation effective
```

| 명령 | 사전 조건 | 후속 상태/영향 |
| --- | --- | --- |
| Activate | PENDING, 고객 동의/약정 유효, 인식·이용 정책 충족 | ACTIVE 또는 지급 확인 전 PENDING 유지 |
| SchedulePause/Cancel | ACTIVE/PAUSED/SUSPENDED 중 정책 허용 | 변경 예약만 생성, 효력 발생 시 각각 PAUSED/CANCELLED |
| Pause | ACTIVE, 효력일 도래 | 기본 다음 경계에서 청구 대상 중단, 기존 확정 채권 유지 |
| Resume | PAUSED, 기존 미납 및 계약 조건 검토 | ACTIVE, 기본 재개일을 새 anchor로 설정, 새 이용기간 생성 |
| Suspend | ACTIVE, 회수정책 종료 또는 권한 있는 수동 명령 | SUSPENDED, 신규 청구 기본 중단, 기존 채권 회수 계속 |
| Restore | SUSPENDED, 정책상 이용 자격 충족. 미납 정지는 납부·감액·청구 취소로 미수가 0원이 되면 자동, 상각이면 담당자가 판단(requirements.md Q38) | ACTIVE; 미래 기간만 재개, 미납 원금 자동 수정 금지 |
| Cancel | 적용 예약 또는 즉시 정책에 부합 | CANCELLED 종료 상태, 신규 회차 생성 중단, 기존 채권 존속 |

- CANCELLED → ACTIVE 금지; 재가입은 신규 subscription_id.
- 이용권(entitlement)은 구독의 계약 상태와 별도다. 예: ACTIVE 계약이지만 기간의 지급 승인 전 콘텐츠 이용은 제한할 수 있다. 서비스 이용 시점과 결제 실패 시 정지 조건은 DEC-01/08에 따라 결정한다.
- `ACTIVE`라는 상태만으로 채권 확정 명령을 실행하지 않는다. 계약 효력·기간·인식 조건을 각각 검사한다.
- 변경 예약은 같은 유효일에 대해 deterministic 순서를 사용한다: 해지 > 일시정지/이용정지 > 가격/청구 기준 변경 > 신규 회차 발행. 충돌 예약은 사전에 취소/거부하고 스케줄러 실행 시 재검증한다.
- 청구 생성 직전 스케줄러는 해당 유효일까지 적용되어야 할 변경을 먼저 처리한다. 처리 실패로 계약이 불명확하면 해당 구독 발행 보류 및 알림. 보류된 변경을 다시 확인받아 적용하면 밀린 회차는 바뀐 조건으로, 취소하면 이전 조건으로 확정한다(requirements.md Q32, Q36).
- 결제수단 변경을 기다리며 멈춘 회수는 마지막 재시도일이 지나도 미수가 있으면 재시도 소진과 같은 미납 정지로 SUSPENDED가 된다(requirements.md Q46).

## TD-06. 청구 회차 식별 및 스케줄 계산

> **PRD 매칭 코멘트 (TD-06, 직접 연결 12개):**
> - [PRD:R01-03] “고객별로 가입일, 요금제, 과금 주기, 청구 기준일, 할인 조건 및 구독 상태를 관리한다.”
> - [PRD:R01-04] “구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다.”
> - [PRD:R01-05] “운영자는 일시정지, 재개, 해지 등 상태 변경을 수행하고 결과를 확인할 수 있다.”
> - [PRD:R01-06] “금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다.”
> - [PRD:R02-01] “이용 시작일·종료일, 청구일, 납부기한, 자동결제 예정일, 실제 납부일을 구분하여 표시한다.”
> - [PRD:R02-02] “가입 기준일, 과금 주기, 월말, 윤년, 일시정지 및 재개 조건을 반영하여 다음 청구일을 산정한다.”
> - [PRD:R02-03] “결제 예정일을 변경하는 업무와 이용기간 자체를 변경하는 업무를 구분한다.”
> - [PRD:R02-04] “중도 가입·해지·일시정지 및 요금제 변경의 일할 계산 여부와 계산 기준을 일관되게 적용한다.”
> - [PRD:R03-01] “동일한 구독의 청구 회차를 유일하게 식별한다. 날짜 변경만으로 별도 회차가 생성되지는 않는다.”
> - [PRD:R04-05] “미회수 금액과 납부기한에 따라 연체 여부를 판단한다. 결제 실패 자체를 연체로 보지 않는다.”
> - [PRD:R06-02] “고객별 구독 상태와 모든 회차의 청구 예정액·확정액·회수액·미수잔액을 함께 조회한다.”
> - [PRD:R10-03] “납부기한 기준으로 미도래·1~30일·31~60일·61~90일·90일 초과 등의 연체 기간별 잔액을 제공한다.”

### 6.1 식별과 날짜

- `cycle_id` 및 `(subscription_id,cycle_number)`는 영구 불변. 청구일은 식별자가 아니다. 한 구독의 유효 이용기간은 서로 겹치지 않는다. pause/해지에 따른 의도된 공백 허용.
- `service_start` 포함, `service_end` 제외. `anchor_day`에 해당 날짜가 없으면 월말. 직전 실제 날짜가 아니라 최초 anchor_day로 다음 달 목표일 계산.
- `billing_date` = 기본 이용 시작일, `due_date` = 계약상의 납부일, `collection_date` = 자동결제 예정일. 납부기한 변경은 승인된 계약 변경과 추가 청구(DEC-11)에 한하며 단순 자동결제일 변경은 due date 및 period를 변경하지 않는다. `collection_date`는 `due_date`까지만 옮길 수 있고 그 뒤로 옮기는 요청은 거부한다(requirements.md Q35). 결제 실패 뒤의 재시도일은 이 제한을 받지 않는다. 추가 청구가 늦추는 것은 채권의 `due_date`이고 확정된 회차의 `due_date`는 그대로 둔다. 연체는 채권의 `due_date`로 판단한다.
- 회차 상태: PLANNED → FINALIZED. 확정 후 금액 변경은 문서 조정, 회차/원본 기간은 그대로. 정지로 건너뛴 기간에는 회차를 만들지 않고 회차 번호도 쓰지 않는다.
- UI/API는 날짜와 기준일 변경 후 예상 금액을 반환하고 확정 스케줄인지 예측값인지 표시한다.

```text
# PRD R02-02, UAT-01: 월말 clamp 및 anchor drift 방지
anchorDate(yearMonth, anchorDay) =
  LocalDate(yearMonth.year, yearMonth.month, min(anchorDay, daysInMonth(yearMonth)))

nextBoundary(start, anchorDay) =
  first anchorDate(month, anchorDay) strictly after start
# 정상 회차는 다음 달 anchor, stub은 같은 달 anchor 가능
```

| 시작 | 다음 경계 | 회차 일수(시작 포함/끝 제외) |
| --- | --- | --- |
| 2027-01-31, anchor=31 | 2027-02-28 | 28 |
| 2027-02-28, anchor=31 | 2027-03-31 | 31 |
| 2028-01-31, anchor=31 | 2028-02-29 | 29 |
| 2028-02-29, anchor=31 | 2028-03-31 | 31 |

### 6.2 기준일 변경의 stub period

예: 이미 확정된 이용기간 [1/31, 2/28)을 변경하지 않고 다음 회차부터 anchor=15로 변경하면, [2/28, 3/15) 보정 회차, [3/15, 4/15) 정상 회차를 구성한다. 보정 회차 요금은 새 anchor 기준의 해당 명목 회차 [2/15, 3/15) 대비 실제 제공 일수로 일할 계산한다. 차후 정상 회차로 복귀한다. 날짜는 각 월의 clamp를 적용하고 0일/겹침/비정상 공백은 검증에서 거부한다.

- 동일한 PLANNED 회차의 기준일 변경은 해당 cycle identity를 보존하고 기간 변경 이력을 남긴다. 미래 예측용 회차를 여러 개 영구 확정하지 않아 복잡한 재번호 부여를 피한다.
- 이미 확정된 기간을 즉시 단축하는 변경은 원본 기간 자체의 수정이 아니라 서비스 이용권 종료와 청구 조정으로 기록한다(금액 계산 및 receipt 조정 TD-07/09). 다음 회차는 원본 기간과 겹치지 않도록 현재 MVP에서는 즉시 anchor 변경을 금지한다.
- 시간 경계: due_date까지는 기한 내, 현지 date > due_date이고 balance > 0이면 연체. 재시도 횟수로 연체 판단하지 않는다.

## TD-07. 금액 계산 엔진 및 스냅샷

> **PRD 매칭 코멘트 (TD-07, 직접 연결 8개):**
> - [PRD:R01-06] “금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다.”
> - [PRD:R01-07] “과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다.”
> - [PRD:R02-04] “중도 가입·해지·일시정지 및 요금제 변경의 일할 계산 여부와 계산 기준을 일관되게 적용한다.”
> - [PRD:R02-05] “요금제 변경에 따른 추가 청구, 차감 또는 다음 회차 반영액을 명확히 구분한다.”
> - [PRD:R02-06] “정액 할인, 정률 할인, 할인 기간, 할인 적용 순서와 중복 할인 가능 여부를 관리한다.”
> - [PRD:R02-07] “원 단위 반올림, 할인액 상한, 세금 적용 기준 등 금액 계산 원칙을 명시한다.”
> - [PRD:R02-08] “고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다.”
> - [PRD:R02-09] “청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다.”

### 7.1 결정적 계산 계약

`PricingEngine.calculate(PricingInput) -> PricingResult`는 DB 쓰기, 현재 시각 읽기, 외부 호출 없는 순수 함수다. 입력: term/policy version, cycle range 및 reference range, price, 할인 적용 순번, 변경일, 기존 확정 line의 금액/이미 조정된 구간, currency, algorithm_version. 출력: 각 산정 line, 산식, 분수 및 반올림 근거, 합계, 입력 해시.

```text
# PRD R02-06, R02-07: 적용 순서, 할인 상한, 반올림
fullPrice = plan_price
net = fullPrice
for discount in prescribed_order:
  if eligible:
    raw = net * rate_basis_points / 10000   # 정률 또는 정액
    discountAmount = min(net, roundHalfUp(raw))
    net = net - discountAmount
return net

# PRD R02-04, R02-05: 실제 회차 기준 일할
prorated(netPrice, eligibleDays, referenceDays) =
  roundHalfUp(netPrice * eligibleDays / referenceDays)
```

- 비율은 0~10000 bps, 정액은 0 이상, 할인 후 가격은 0 이상. 구현에서 BigDecimal 또는 overflow 없는 정수 분수 연산. 할인 순서와 반올림 단계는 DEC-05/06에 따라 고정, 지원 범위 안에서만 운영자가 설정.
- 월 정액 순요금에 할인을 적용한 뒤 실제 정상/보정 기간 일할 계산. 표시 line에는 기본액·할인액·일할 차이·조정 line을 분리하고 해당 line 합이 문서 총액과 일치한다.
- 첫 N개 할인은 실제 최초 청구 확정 회차당 ordinal 1 증가(0원 할인 회차 포함). 정지로 건너뛴 기간과 재발행은 추가 소비 없음. 결제 실패/취소는 기존 ordinal 재사용/차감 없음. 할인 만료 방식은 정책 승인 대상.
- 즉시 플랜 변경: 현재 제공 중인 서비스 segment를 변경일 경계로 분할. 기존 확정된 유효 순요금(할인 반영)의 잔여기간 가치에 대한 credit + 새로운 순요금의 잔여기간 debit. 같은 변경구간에 대한 반복 credit을 방지하기 위해 line별 service range, 원본 line, 이미 조정된 잔여부분을 보존한다.
- 한 회차에 반복 변경이 발생하는 경우 반올림 누적 차이를 통제하기 위해 각 유효 segment의 확정 금액을 기반으로 남은 가치를 배분한다. 이미 차감/배분한 부분을 다시 차감하지 않으며 마지막 부분에 남은 원 단위 잔액을 귀속시킨다. 각 segment 배분 합은 원래 확정 line 금액과 같아야 한다. MVP는 효력일 단위, 동일 날짜 반복 변경 거부 또는 기존 미적용 예약 대체.
- 차액 다음 회차 합산 선택 시 미확정 예정 line으로 보존. 그 자체는 확정 채권이 아니다; 합산 예정액과 기존 유효 채권을 중복 집계하지 않는다. 기존 확정 금액 감액 정정은 원 채권을 수정 거래로 반영한다.
- 세금 처리는 DEC-13 검토 전 고정 총액 테스트만 허용. 실제 세법/반올림 규칙을 코드가 추정하지 않는다.

| 케이스 | 기대 결과 |
| --- | --- |
| 10,000원, 20% 후 1,000원 | 7,000 |
| 10,000원, 1,000원 후 20% (지원되는 정책일 때) | 7,200 |
| 1,000원, 2,000원 할인 | 0 |
| 30일 중 15일 남음, 월 10,000→15,000원, 할인 없음 | credit -5,000 / debit +7,500 / 순차액 +2,500 |
| 31일 기준 10,000원 중 15일만 제공 | HALF_UP(150000/31) = 4,839 |
| 과거 확정 이후 가격 12,000원 발행 | 기존 snapshot 재계산 결과 불변 |

`pricing_snapshots`에는 원본 입력, 정책 버전, 산식, 단가/분모/잔여 일수, 각 반올림 결과, 할인 ordinal, algorithm_version, 총액을 저장한다. 변경 이후에도 해당 청구서의 UI 표시와 검증에 당시 자료만 사용한다.

## TD-08. 청구서 확정과 채권 인식

> **PRD 매칭 코멘트 (TD-08, 직접 연결 11개):**
> - [PRD:R01-07] “과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다.”
> - [PRD:R02-05] “요금제 변경에 따른 추가 청구, 차감 또는 다음 회차 반영액을 명확히 구분한다.”
> - [PRD:R02-08] “고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다.”
> - [PRD:R02-09] “청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다.”
> - [PRD:R03-01] “동일한 구독의 청구 회차를 유일하게 식별한다. 날짜 변경만으로 별도 회차가 생성되지는 않는다.”
> - [PRD:R03-02] “동일 회차의 원본 청구는 중복 확정하지 않는다. 적법한 추가 청구·차감·재발행은 기존 청구와 구분한다.”
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.” — 설계 근거: FinalizeCycle의 operationKey와 원본 확정 검사를 통해 업무 재실행의 중복 원본 발생을 차단한다. 외부 결제·수납의 중복 반영은 TD-10/11/13/15와 함께 보장한다.
> - [PRD:R03-06] “취소 및 재발행이 필요한 경우 원본, 취소 사유, 대체 청구 간 관계를 확인할 수 있다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
> - [PRD:R07-01] “확정 청구 금액은 직접 덮어쓰지 않고 추가 청구 또는 차감 내역으로 정정한다.”
> - [PRD:R07-02] “청구 취소 시 원본 청구, 취소 대상 금액, 사유 및 잔여 채권을 확인할 수 있다.” — 설계 근거: VOID_NOTE 및 root/replaces 연결로 원본, 감액·취소 및 대체 내역을 유지한다.
>
> **범위 근거:** PRD §3 채권 인식 전제.

### 8.1 문서 종류와 제약

| 종류 | 의미 | 금액/채권 영향 |
| --- | --- | --- |
| ORIGINAL | 최초 확정 원본 | 0 이상. 양수는 ORIGIN |
| DEBIT_NOTE | 추가 청구 | 양수 ADD_CHARGE |
| CREDIT_NOTE | 차감 | 음수 CREDIT |
| VOID_NOTE | 유효 원본 계열 전체/허용 부분 취소 | 음수, 관련 원 채권 조정 |
| REPLACEMENT | 취소된 원본 계열의 대체 확정 | 0 이상 REISSUE_CHARGE; 같은 채권 범위 유지 |

회차당 원본 문서 1개, 채권 범위 1개. 이후 새 문서는 동일 cycle을 참조한다. REPLACEMENT는 root_id 및 직전의 대체 대상 replaces_id를 보존하며, 직전 문서가 전액 취소된 경우만 허용하고 동일 문서에 replacement 두 개를 허용하지 않는다. 추가 청구/감액은 조정 문서이며 새로운 회차가 아니다. 확정 문서의 가격·line·날짜는 수정하지 않고 별도 조정 문서로 보존한다. 문서 취소 상태는 원본+유효 취소 내역에서 판단한다.

### 8.2 확정 트랜잭션

```text
# PRD R03-01, R03-02, R03-05, PRD §3: 지급의무 확정 및 단일 원본
FinalizeCycle(subscriptionId, cycleNumber, operationKey):
  BEGIN
    lock customer financial mutex
    load subscription/terms/cycle, validate current versions
    if original already exists: return its stored result (same intent)
    validate due cycle, effective scheduled changes, eligibility
    pricing = PricingEngine.calculate(current approved input)
    create immutable pricing snapshot and ORIGINAL invoice/lines
    create one receivable scope for cycle
    if pricing.total > 0: append ORIGIN movement
    mark cycle FINALIZED, allocate discount ordinal once
    create audit record and outbox events
  COMMIT
  return invoiceId, receivableId, recognized amount
```

위 동작은 한 DB 트랜잭션 내 성공 또는 롤백한다. 확정 조건이 미충족되면 회차를 확정하지 않고 채권과 회수 건도 만들지 않는다. 새 원본 발생액이 0원인 경우 수납 없이 ZERO_CHARGE로 종료하고 자동결제하지 않는다.

**추가 청구의 납부기한**은 고객 락 안에서 추가 청구를 원장에 기록하기 전에 정한다(DEC-11).

```text
# requirements.md Q12, Q33, Q42: 연체 중 업그레이드로 기존 연체가 풀리지 않게 한다
dueDateForAdditionalCharge(receivable, today) =
  if today <= receivable.dueDate: receivable.dueDate      # 기한 전이면 그대로
  else if receivable.balance == 0: today + 7 days         # 늦춘 뒤 ADD_CHARGE를 기록
  else: receivable.dueDate                                # 미수가 남음. 추가 금액도 바로 연체
```

미리보기와 적용 사이에 수납이 일어나 납부기한이 달라지면 미리보기가 달라진 것으로 보고 PREVIEW_STALE로 거부한다.

**취소 후 대체**는 현재 원본/대체 문서와 그에 속하는 유효 조정들을 합한 순원금 P의 전액 취소, 필요한 충당 취소 및 상각 취소, VOID_NOTE 기록, 승인된 REPLACEMENT 발행을 원자적 복합 업무로 처리한다. 이미 받은 돈은 미충당 수납금으로 보존하며 승인된 동일 고객 재충당 지시가 있는 경우만 새 잔액에 충당한다. 재발행 중 원본과 대체문서 두 건이 동시에 살아 있는 상태를 만들지 않는다. 이전 할인 ordinal을 재사용하며 이전 금액/취소/대체 관계는 감사 조회에 남긴다. 대체 뒤 미수가 남으면 재발행일에 자동결제를 남은 횟수 안에서 다시 예약한다(requirements.md Q37).

## TD-09. 채권 보조원장 및 금액 조정

> **PRD 매칭 코멘트 (TD-09, 직접 연결 24개):**
> - [PRD:R02-05] “요금제 변경에 따른 추가 청구, 차감 또는 다음 회차 반영액을 명확히 구분한다.”
> - [PRD:R02-09] “청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다.”
> - [PRD:R03-06] “취소 및 재발행이 필요한 경우 원본, 취소 사유, 대체 청구 간 관계를 확인할 수 있다.”
> - [PRD:R04-05] “미회수 금액과 납부기한에 따라 연체 여부를 판단한다. 결제 실패 자체를 연체로 보지 않는다.” — 설계 근거: 미수잔액 및 현지 납부기한을 사용하여 연체 상태를 별도 도출한다.
> - [PRD:R04-06] “재시도 종료 후 이용정지 또는 해지 여부를 정책에 따라 처리하고 이미 확정된 채권은 별도로 관리한다.”
> - [PRD:R05-07] “잘못 충당한 수납 내역은 사유를 기록하여 취소 또는 재충당할 수 있다.”
> - [PRD:R05-08] “유효 수납액과 채권 잔액에 근거하여 미납·부분 수납·완납 여부를 판단한다. 운영자가 상태값만 임의 변경하여 완납 처리할 수 없다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
> - [PRD:R06-02] “고객별 구독 상태와 모든 회차의 청구 예정액·확정액·회수액·미수잔액을 함께 조회한다.”
> - [PRD:R06-03] “주요 조건 및 거래 변경 시 변경 전후 값, 적용 시점, 처리자, 사유 및 승인 이력을 보존한다.”
> - [PRD:R07-01] “확정 청구 금액은 직접 덮어쓰지 않고 추가 청구 또는 차감 내역으로 정정한다.”
> - [PRD:R07-02] “청구 취소 시 원본 청구, 취소 대상 금액, 사유 및 잔여 채권을 확인할 수 있다.”
> - [PRD:R07-03] “이미 수납한 금액이 있는 경우 청구 차감과 환불 또는 미충당 수납금 전환을 별도로 처리한다.”
> - [PRD:R07-04] “결제 취소·환불·차지백 발생 시 기존 수납과 충당에 미치는 영향을 기록한다. 계약상 지급 의무가 남는 경우 채권 회수 상태를 갱신한다.”
> - [PRD:R07-05] “회수 불가능 채권은 승인된 사유에 따라 상각한다. 원래 채권과 회수·상각 내역은 보존한다.”
> - [PRD:R07-06] “잘못된 조정 및 상각의 정정, 상각 후 회수는 기존 거래와 연결하여 처리한다.”
> - [PRD:R08-01] “채권별 최초 발생액, 추가 청구액, 차감액, 유효 충당액, 상각액, 미수잔액을 표시한다.”
> - [PRD:R08-02] “각 금액 변동 시점, 거래 유형, 원본 거래 관계, 변동 후 잔액을 조회한다.”
> - [PRD:R08-03] “특정 기준일의 채권 잔액 및 거래 내역을 확인한다.”
> - [PRD:R08-04] “마감 이후의 정정은 원본 이력을 보존하고 적절한 귀속일과 조정 사유를 확인할 수 있어야 한다.”
> - [PRD:R08-05] “수납 충당액은 확인된 유효 수납금과 회수 가능한 미수잔액을 초과하지 않아야 한다. 초과 금액은 미충당 수납금으로 관리한다.”
> - [PRD:R09-05] “채권 현황과 외부 회계 자료를 기준일별로 비교하고 필요한 내역을 조회·내보낼 수 있다.”
> - [PRD:R10-02] “발생 채권, 회수액, 미수잔액, 연체액, 상각액, 미충당 수납금을 구분하여 제공한다.”
> - [PRD:R10-03] “납부기한 기준으로 미도래·1~30일·31~60일·61~90일·90일 초과 등의 연체 기간별 잔액을 제공한다.”

### 9.1 금액의 원천과 투영

채권 금액의 source of truth는 immutable `receivable_movements`이다. `receivables`의 amount 필드는 트랜잭션 안에서 동일하게 갱신되는 조회용 투영(검증 가능한 캐시)이다. 보조원장은 고객별 채권 회수 원장이고, 회사의 총계정원장/복식부기 전체를 구현한다고 주장하지 않는다.

```text
P = ORIGIN + ADD_CHARGE + REISSUE_CHARGE - CREDIT - VOID
    + credit/charge reversal effects  # 순확정 채권액
A = active net allocation            # 유효 수납 충당액
W = net writeoff                     # 상각 - 상각취소
B = P - A - W                        # 미수잔액

REQUIRED: P >= 0; A >= 0; W >= 0; B >= 0; A + W <= P
```

| movement kind | P 변화 | A 변화 | W 변화 | balance 영향 |
| --- | ---: | ---: | ---: | ---: |
| ORIGIN, ADD_CHARGE, REISSUE_CHARGE | +x | 0 | 0 | +x |
| CREDIT, VOID | -x | 0 | 0 | -x |
| ALLOCATE | 0 | +x | 0 | -x |
| UNALLOCATE | 0 | -x | 0 | +x |
| WRITE_OFF | 0 | 0 | +x | -x |
| REVERSE_WRITE_OFF | 0 | 0 | -x | +x |
| REVERSE_CREDIT / approved debit correction | +x | 0 | 0 | +x |
| REVERSE_DEBIT | -x | 0 | 0 | -x |

`amount_signed`는 B 기준 부호이며 종류로 P/A/W 영향을 분해한다. `balance_after`는 기록 순서의 거래 후 잔액이다. 원 거래와 역거래는 독립 ID, 역거래 누계는 원 거래의 유효 잔여액 이하, 역거래에 대한 정정도 원래 효과와 유효 잔여를 추적한다. 금융 command의 `operation_key` 및 line role/ref uniqueness로 movement 중복 생성 방지. 단일 operation은 여러 금융 movement를 원자적으로 기록할 수 있다.

### 9.2 채권 상태는 잔액으로 도출

| 조건 | collectionState | 종료 상세 |
| --- | --- | --- |
| B>0, A=0 | OPEN | 미수납 (일부 상각 등 상세 표시) |
| B>0, A>0 | PARTIALLY_PAID | 부분 수납 |
| B=0, P>0, A=P, W=0 | PAID | 수납 완납 |
| B=0, W>0 | CLOSED_WRITTEN_OFF | 상각 포함 종료; 실제 회수액 별도 |
| P=0, A=W=0, 유효 취소/차감 존재 | CLOSED_ADJUSTED | 전액 취소/차감 종료 |
| P=0, A=W=0, 최초 0원 확정 후 금액 거래 없음 | ZERO_CHARGE | 청구액 없음 |

- `overdue = B>0 && businessDate>due_date`. completed 채권에는 해당 없음.
- 수납 취소/환불/추가 청구는 B를 다시 증가시킬 수 있으므로 PAID는 종단 상태가 아니다. 운영자는 파생 상태를 직접 수정할 수 없고 거래를 입력한다.
- 조정으로 순금액이 0이 된 것과 돈을 받았다는 것을 구분하여 고객 및 재무 리포트에 표시한다.

### 9.3 차감, 환불, 상각

```text
# PRD R07-01, R07-03, R08-05: 이미 납부된 청구의 감액
Credit(receivableId, x, approval, operationKey):
  lock customer and relevant records
  assert 0 < x <= P; validate approval, version, effective policy
  targetP = P - x
  excess = max(0, A + W - targetP)
  reverseWriteoff = min(W, excess)
  unallocate = excess - reverseWriteoff
  append approved writeoff reversals (if required)
  reverse existing effective allocations by deterministic order
      (latest allocation first within same receivable; policy-approved)
  append CREDIT and immutable credit note
  update AR + receipt projections, audit, outbox in one transaction
  assert no negative balances; funds released are unallocated
```

승인 화면에 감액으로 생기는 상각취소·충당취소 금액 및 미충당 수납금을 표시한다. 조정 후 실제 환불이 필요하면 별도 refund command로 처리한다. 승인 한 건에 조정 및 연계된 역거래의 preview/digest를 포함하며 잔액 변동 시 재승인한다.

**예시 (이미 완납된 10,000원에서 3,000원 감액 후 환불):**

| Operation | P | A | W | B | 수납 순액 | 미충당 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 발행 | 10,000 | 0 | 0 | 10,000 | 0 | 0 |
| 수납+충당 | 10,000 | 10,000 | 0 | 0 | 10,000 | 0 |
| 감액·충당취소(같은 TX) | 7,000 | 7,000 | 0 | 0 | 10,000 | 3,000 |
| 실제 3,000 반환 확정 | 7,000 | 7,000 | 0 | 0 | 7,000 | 0 |

실제 채권이 남는 지급 취소는 수납 취소 및 충당 해제로 B가 증가한다. 감액과 수납 반환을 각각 별도로 기록하되 원금을 환불액만큼 추가 차감하지 않는다.

**상각:** 0 < amount <= B, 승인 필요. WRITEOFF는 수납이나 법적 채권 소멸로 가정하지 않는다. 상각된 채권의 2,000원 회수가 가능한 업무라면 승인된 `REVERSE_WRITE_OFF` 2,000으로 B를 복원한 후 확인된 수납금 2,000을 충당한다. 기존 상각 이력 보존. 상각 후 회수 방식은 재무 정책으로 최종 승인한다.

상각으로 미수가 없어져도 미납으로 인한 이용정지는 자동으로 풀지 않으며(requirements.md Q38), 고객에게 알리지 않는다(Q40).

**감액의 정정:** 잘못한 감액은 승인받아 `REVERSE_CREDIT`으로 되돌린다. 원래 CREDIT을 가리키고, 정정액의 누계는 그 감액을 넘지 않는다. 되돌린 만큼은 DEBIT_NOTE로 다시 청구하며 원본과 감액 문서는 고치지 않는다. 감액 때 풀린 충당과 상각은 저절로 되살리지 않는다(requirements.md Q41). 납부기한과 자동결제는 업그레이드의 추가 청구와 같다(Q42).

### 9.4 특정 기준일 잔액·마감

- 금융 movement에 posting_date와 recorded_at을 모두 보존한다. `asOfDate`: posting_date <= 기준 현지 일자. `knownAt`: recorded_at <= 조회 시점. 답하기 전에 그 고객의, 여러 고객의 합계면 모든 고객의 진행 중인 거래가 끝나기를 기다린다. 기다리지 않으면 이미 답한 시점의 기록이 뒤늦게 저장된다. '현재 알고 있는 과거 기준일 잔액'과 '그 당시 알고 있던 잔액'은 구별하여 API에 두 조건을 명시한다. 둘 다 외부 거래 발생일과 다를 수 있다.
- 마감된 귀속일의 거래나 원본 entry 변경 금지. 늦게 확인된 외부 거래와 정정은 승인 정책에 따라 열린 귀속일에 기록하며 원 발생 시각/대상 기간을 보존한다. 마감 잠금과 금액 기록은 TD-13 공통 락 규칙을 사용한다.
- 충당의 귀속일은 입금일과 채권 발생일(ORIGIN의 귀속일) 중 늦은 날이고, 그날이 마감됐으면 다음 열린 날짜다. 수납 쪽과 채권 쪽의 충당 기록은 귀속일이 같고, 수납 자체는 입금일에 귀속한다(requirements.md Q50). 추가 청구일도 발생일로 본다. 입금일부터 차례로 보아, 그날과 그 뒤 모든 날의 기준일 잔액이 충당액 이상인 첫 날이 귀속일이다(Q53). 수납의 기준일 미충당액도 같은 조건을 채워야 한다(Q54). 묶어 둔 환불 금액은 아직 미충당액에 든다. 충당 취소의 귀속일은 거래의 귀속일과 원래 충당의 귀속일 중 늦은 날이다(Q55). 반환의 귀속일도 실제로 일어난 날부터 같은 방법으로 미충당액을 보아 정하고, 실제로 일어난 시각은 `receipt_returns.occurred_at`에 남긴다(Q59). 이 날짜는 고객 락 안에서 원장의 합으로 구한다.
- 과거 기준일 집계는 현재 projection을 사용하지 않고 조건에 해당하는 movement 합으로 계산한다. `balance_after`는 기록 순서 기준이므로 과거 posting 순서로 재해석하지 않는다.
- 감사/대사 작업은 원장 합과 projection 비교. 차이가 발견되면 대상 업무 중지 및 운영 case; 확인 없이 임의 보정하지 않는다.

## TD-10. 수납·충당·수납금 반환 설계

> **PRD 매칭 코멘트 (TD-10, 직접 연결 17개):**
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.”
> - [PRD:R03-07] “자동결제와 수기 수납이 경합하여 실제 과납이 발생하면 초과 수납금을 별도 보존하고 정리하도록 안내한다.”
> - [PRD:R05-01] “자동결제, 계좌입금, 기타 인정되는 납부 내역을 수납 거래로 관리한다.” — 설계 근거: PG 지급 확인과 확인된 계좌입금을 공통 Receipt로 정규화한다.
> - [PRD:R05-02] “입금일, 입금자, 거래 식별 정보, 실수납액, 수납수단 및 증빙을 확인한다.” — 설계 근거: 수납 고유 외부 참조, 발생시각, 증빙 및 유효한 지급 확인을 수납 생성의 조건으로 삼는다.
> - [PRD:R05-03] “수납 담당자는 확인된 입금을 특정 청구 또는 채권에 수기로 충당하고 처리자·사유를 기록한다.”
> - [PRD:R05-04] “한 채권에 여러 수납 거래를 충당하는 부분 수납을 지원한다.”
> - [PRD:R05-05] “한 입금으로 여러 채권을 회수할 경우 충당 금액과 충당 순서를 확인한다.”
> - [PRD:R05-06] “고객 일치 여부가 불명확한 입금 또는 과납액은 미충당 수납금으로 관리한다.”
> - [PRD:R05-07] “잘못 충당한 수납 내역은 사유를 기록하여 취소 또는 재충당할 수 있다.” — 설계 근거: 원 allocation을 참조하는 UNALLOCATE 및 복합 재충당 명령으로 정정을 기록한다.
> - [PRD:R05-08] “유효 수납액과 채권 잔액에 근거하여 미납·부분 수납·완납 여부를 판단한다. 운영자가 상태값만 임의 변경하여 완납 처리할 수 없다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
> - [PRD:R07-03] “이미 수납한 금액이 있는 경우 청구 차감과 환불 또는 미충당 수납금 전환을 별도로 처리한다.”
> - [PRD:R07-04] “결제 취소·환불·차지백 발생 시 기존 수납과 충당에 미치는 영향을 기록한다. 계약상 지급 의무가 남는 경우 채권 회수 상태를 갱신한다.” — 설계 근거: 환불·차지백은 receipt 반환과 유효 충당 취소를 연결해 잔여 지급 의무를 반영한다.
> - [PRD:R07-06] “잘못된 조정 및 상각의 정정, 상각 후 회수는 기존 거래와 연결하여 처리한다.”
> - [PRD:R08-05] “수납 충당액은 확인된 유효 수납금과 회수 가능한 미수잔액을 초과하지 않아야 한다. 초과 금액은 미충당 수납금으로 관리한다.”
> - [PRD:R09-01] “결제 내역, 은행 입금 내역, 결제 취소·환불 등 외부 자료와 내부 거래를 비교한다.”
> - [PRD:R10-02] “발생 채권, 회수액, 미수잔액, 연체액, 상각액, 미충당 수납금을 구분하여 제공한다.”

### 10.1 수납 균형

```text
G = confirmed gross receipt
R = confirmed returns (refund, reversal, chargeback; net of confirmed restorations)
A_r = sum(signed allocations where receipt = r)
H = pending refund reservation
U = G - R - A_r              # 미충당 수납금
V = U - H                    # 추가 충당/반환 가능 금액

REQUIRED: 0 <= R <= G; 0 <= A_r; 0 <= H <= U; 0 <= U
```

Receipt는 성공한 PG 지급 확인 또는 검증된 입금 기록에 한해 생성한다. 은행 등록은 source_account + 외부 거래 ID로 식별; 거래 ID가 없는 증빙은 수기 검토용 케이스로 두며, 고유한 확인 참조 부여 및 승인 전 지급 확인 확정 금지. 입금자 불명은 customer_id NULL, 충당 불가. 동일 원 거래에 대한 webhook ID가 여러 개여도 경제적 거래 ID 유일성으로 중복 방지한다. 외부 승인만 있고 확정된 결제/수납이 아닌 경우 receipt를 생성하지 않는다(정확한 PG 상태 계약 확인).

| kind | 수납금에 대한 효과 | 연계 AR 거래 |
| --- | --- | --- |
| RECEIVE | G 증가(원본 수납 1회) | 없음 |
| ALLOCATE | A_r 증가, U 감소 | ALLOCATE |
| UNALLOCATE | A_r 감소, U 증가 | UNALLOCATE |
| REFUND_RESERVED / RELEASED | H 증가/감소 | 없음 |
| REFUND_CONFIRMED / CHARGEBACK | R 증가, U 감소(필요 시 사전 충당취소) | 필요한 UNALLOCATE |
| RETURN_RESTORED | R 감소(검증된 실제 복원) | 필요 시 별도 충당 |

receipt_movements는 수납금 변동을 기록하며 `available_after`는 V를 의미한다. 각 원장 allocation entry와 receipt movement는 동일 operation id 및 allocation id로 연결.

### 10.2 수납 후 충당

```text
# PRD R05-03, R05-04, R05-05, R05-08, R08-05
Allocate(receiptId, allocations[], operationKey):
  acquire customer lock; validate ownership and proof
  validate every requested amount > 0, same customer and KRW
  validate sum(request.amount) <= receipt.V
  for each AR, validate total requested to that AR <= AR.B
  create allocation rows + paired AR and receipt movements
  update all projections, audit and outbox atomically
```

- 수동 요청은 운영자가 지정한 금액을 그대로 검증하고 부족하면 409 BALANCE_CHANGED로 실패한다(임의 부분 처리 금지). 자동 카드 성공 수납은 `min(receipt.V, target.B)`만 충당한다. 나머지는 U에 남긴다. 충당할 채권이 이미 닫혔으면 수납 자체는 보존.
- 명시 대상 없는 계좌 입금은 증빙과 고객을 확인한 다음 승인된 정책에 따라 (due_date, cycle_number, id) 정렬로 제안. 최초 버전은 담당자가 확인 후 충당. 여러 채권 충당은 한 operation으로 지원하되 대량 자동 매칭은 P1.
- 이미 충당된 금액의 취소는 UNALLOCATE row(음수)로 원 allocation ID를 참조한다. 누적 취소 <= 해당 원 allocation의 유효액. 취소·재충당을 한 복합 명령으로 수행할 수 있다. 이미 반환 확정된 수납을 다시 충당하지 않는다.
- 충당 취소로 미수가 다시 생겨도 자동결제와 이용정지는 자동으로 다시 하지 않는다. 담당자가 처리한다(requirements.md Q39).
- 다른 고객 채권에 직접 충당하지 않는다. 잘못 고객에게 귀속된 수납은 충당/환불 예약 없는 미충당 상태에서 증빙과 승인으로 매칭 정정한다. 고객 간 이전은 P0에서 금지하고 재무 조사로 넘긴다.

### 10.3 환불·취소·차지백

- 환불은 원 수납 및 미충당 사용 가능한 잔액을 대상으로 한다. 원 결제의 환불 가능 여부/금액은 PG 확인 필요.
- 경우에 따라 기존 충당을 먼저 해제하고(실제 지급 의무가 남으면 B 복원), 수납의 V를 계산한 후 H에 환불 예정액 예약. 환불 승인/요청 TX와 외부 송신을 분리. 실제 지급 확인 전 R을 증가시키지 않는다.
- 환불 상태 REQUESTED → DISPATCHING → UNKNOWN | SUCCEEDED | FAILED. 미확인 환불은 H를 유지하며 동일 request key로 결과 확인; 확정 실패 시 H 해제. 확정 성공 시 H 감소, R 증가를 같은 TX에서 처리. 부분 성공/부분 반환은 외부 거래 ID별 독립 성공금액 검증.
- 결제사를 거치지 않은 수납(계좌입금 등)은 담당자가 직접 송금해 환불한다(requirements.md Q43). 승인 실행 때 H에 묶고, 송금 거래번호와 증빙을 등록하면 확정 성공, 송금하지 못한 사유를 등록하면 확정 실패로 처리한다. 외부 호출이 없으므로 DISPATCHING과 UNKNOWN을 거치지 않으며, 등록 전에는 REQUESTED로 남는다. 복원 뒤 대조가 끝나지 않았으면 승인 실행을 막는다(R08-06).
- 잘못 등록한 입금은 승인받아 수납 취소(`REVERSE_RECEIPT`)로 바로잡는다(requirements.md Q44). 유효 충당을 최근 것부터 모두 풀고 수납 전액을 CANCELLATION으로 기록한다. 원래 수납과 충당 기록은 남는다. 묶인 환불이 있거나 이미 반환된 금액이 있으면 거부한다. 결제사가 확인한 카드 수납은 대상이 아니며 환불이나 강제 취소로 처리한다. 되살아난 미수의 자동결제와 이용정지는 담당자가 처리한다(Q39).
- 취소한 입금은 취소된 수납을 지정해(`replaces_receipt_id`) 같은 거래번호로 다시 등록한다(requirements.md Q45). 취소된 수납마다 한 번이다. 지정하지 않은 같은 거래번호는 반복 전달로 보고 이미 있는 수납을 돌려준다. 외부 거래와의 비교는 취소되지 않은 수납으로 한다.
- 실패로 확정한 환불이 나중에 성공하면 풀린 금액이 V에 남아 있을 때만 다시 묶어 확정 성공으로 처리하고 차이 건을 남긴다. 이미 썼으면 금액을 바꾸지 않고 차이 건만 남긴다(requirements.md Q51).
- 외부 차지백/강제 취소가 먼저 발생하면 현재 예약 및 충당 관계를 확인하고, 필요한 유효 충당을 취소하여 반환된 금액을 반영한다. 고객의 지급 의무 종료 여부는 별도 credit/void policy에 의한다. 관계 없는 채권을 임의 차감하지 않는다.
- 수납 취소의 승인에는 고객이 있어야 한다. 고객을 모르는 수납은 고객을 먼저 정한다(requirements.md Q58).
- 동시에 환불 요청과 강제 반환이 겹쳐 `R > G` 또는 기존 유효 반환 예약과 모순되는 외부 자료가 오면 raw event는 보존하고 reconcile case를 생성한다. 실제 PG 거래 사실과 내부 금액이 모순된 경우 추가 지급 차단 및 상태 조회 후 승인된 정정; 사용 가능한 잔액이 음수가 되는 원장 반영 금지.
- 반영하지 못한 차지백·강제 취소가 있는 수납은 새 환불과 아직 보내지 않은 환불을 막는다. 재무 담당자가 조사한 뒤 승인을 요청해 반영하거나(V + A_r 안에서만) 차단을 푼다. 차단만 풀면 금액은 바뀌지 않는다(requirements.md Q49).

## TD-11. 결제 주문·시도·외부 불확실성

> **PRD 매칭 코멘트 (TD-11, 직접 연결 13개):**
> - [PRD:R03-03] “기존 회차의 결제 재시도와 다음 회차의 신규 청구를 구분한다. 재시도로 새 채권을 발생시키지 않는다.”
> - [PRD:R03-04] “결제 결과 미확인 상태에서는 실제 승인 여부를 확인한 뒤 후속 결제를 결정한다.”
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.”
> - [PRD:R03-07] “자동결제와 수기 수납이 경합하여 실제 과납이 발생하면 초과 수납금을 별도 보존하고 정리하도록 안내한다.”
> - [PRD:R04-01] “결제 실패, 승인 여부 미확인, 일시적 오류, 카드 만료, 한도 초과 등 원인에 따라 후속 업무를 구분한다.”
> - [PRD:R04-03] “재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다.”
> - [PRD:R04-07] “완납, 청구 취소, 재시도 정책 중단 등 사유가 발생하면 불필요한 추가 결제 요청을 중단한다.”
> - [PRD:R05-01] “자동결제, 계좌입금, 기타 인정되는 납부 내역을 수납 거래로 관리한다.”
> - [PRD:R05-06] “고객 일치 여부가 불명확한 입금 또는 과납액은 미충당 수납금으로 관리한다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
> - [PRD:R07-04] “결제 취소·환불·차지백 발생 시 기존 수납과 충당에 미치는 영향을 기록한다. 계약상 지급 의무가 남는 경우 채권 회수 상태를 갱신한다.”
> - [PRD:R09-01] “결제 내역, 은행 입금 내역, 결제 취소·환불 등 외부 자료와 내부 거래를 비교한다.”
> - [PRD:R09-04] “카드 승인과 결제사 정산금 입금을 구분한다. 정산 시점·수수료 차이를 고객의 미수금과 혼동하지 않는다.”
>
> **범위 근거:** UAT-07, UAT-10.

### 11.1 식별자와 상태

- CollectionCase는 채권 하나의 자동 회수 상태이며 채권마다 하나다. 재시도 일정과 횟수, 중단 사유를 함께 가진다. PaymentAttempt는 실제 외부 지급 요청 한 건. attempt마다 새 외부 멱등키, 금액, 결제수단 token 참조를 고정한다. **불확실한 동일 시도의 통신 재전송에는 동일 키와 동일 요청 payload**를 사용한다.
- 채권마다 동시에 unresolved attempt 하나만 허용한다. DISPATCHING/UNKNOWN이 존재하는 동안은 잔액이 0이 되거나 회수 정책이 중단되더라도 새 시도를 만들지 않고 기존 외부 요청의 추적을 계속한다. 회수가 끝난(CLOSED) 채권에 추가 청구(즉시 업그레이드, 감액 정정, 운영자)나 재발행으로 받을 돈이 생기면 같은 CollectionCase를 다시 시작한다(requirements.md Q34, Q37, Q42). 0원 회차라 CollectionCase가 없으면 새로 만든다. `initial_collection_date`와 `next_attempt_on`을 추가 청구일이나 재발행일로 바꾸고 `attempts_sent`는 이어서 센다. 남은 횟수가 없으면 EXHAUSTED로 두고 담당자가 처리한다. 고객이 직접 낸 결제도 PaymentAttempt로 남기고 같은 unresolved 제약을 지키지만 `attempts_sent`와 다음 예정일에는 넣지 않으며, EXHAUSTED에서도 낼 수 있다(Q47). 복원 뒤 다시 등록한 결제는 종류를 알 수 없어 최대 횟수까지만 센다(Q57). 차지백으로 되살아난 채권은 자동으로 다시 결제하지 않고 담당자가 판단한다.
- 외부 요청 보내기 직전 customer lock을 잡고 B, 정책 및 결제수단, 현재 진행 중 상태를 재검토하여 `PREPARED -> DISPATCHING`을 커밋한다. 금액 변경 시 기존 PREPARED를 CANCELLED_UNSENT 후 새 attempt를 생성한다. DISPATCHING 이후에는 실제 송신 여부가 불확실할 수 있으므로 고객이 납부해도 발송되지 않았다고 단정하지 않는다.

```mermaid
stateDiagram-v2
    [*] --> PREPARED
    PREPARED --> CANCELLED_UNSENT : not sent and no longer needed
    PREPARED --> DISPATCHING : durable dispatch claim
    DISPATCHING --> SUCCEEDED : definitive captured
    DISPATCHING --> FAILED : definitive no charge
    DISPATCHING --> UNKNOWN : timeout or worker lost
    UNKNOWN --> SUCCEEDED : confirmed external transaction
    UNKNOWN --> FAILED : confirmed no charge
    UNKNOWN --> UNKNOWN : query or same-key safe redelivery
```

| 차원 | 중복 방지 키 |
| --- | --- |
| 회수 대상 | receivable_id (기존 cycle) |
| 시도 순번 | UNIQUE(receivable_id, attempt_no) |
| PG 요청 | UNIQUE(provider, provider_request_key) |
| 경제적 수납 거래 | UNIQUE(source, source_account, external_txn_id) |
| 외부 메시지 | UNIQUE(source, event_id) |
| 원장 반영 | UNIQUE(operation_key), movement role/ref uniqueness |

### 11.2 결제 프로토콜 및 트랜잭션

```mermaid
sequenceDiagram
    participant S as Scheduler
    participant D as Database
    participant W as Payment Worker
    participant P as PG
    participant I as Webhook/Query
    S->>D: TX: check AR, create attempt PREPARED + outbox
    W->>D: TX: lock customer, validate balance, claim DISPATCHING
    W->>P: Charge(amount, stable request key)
    alt definitive success
        P-->>W: captured + transaction ID
        W->>D: TX: persist result, receipt, allocation, events
    else no reliable response
        W->>D: TX: UNKNOWN (or lease expires)
        I->>P: query / same-key safe retry if supported
        P-->>I: confirmed result
        I->>D: TX: dedup receipt, allocate up to AR.B, update attempt
    end
```

- PG 응답/웹훅 수신은 동일한 `ConfirmPayment` 처리기로 수렴. 외부 지불 승인·capture·수납 확정 의미는 PG adapter contract에서 명시. 금액, 통화, merchant, request key, 거래 참조를 검증한다.
- 성공 처리 TX: event/경제적 거래 중복 검사 → receipt 생성 1회 → 유효 채권에 가능한 금액만 충당 → attempt 상태 및 collection case 갱신 → outbox, audit. PG 수납 확인은 유효한 거래라면 대상 채권이 이후에 취소되었더라도 무시하지 않고 미충당 수납금에 보존한다.
- 확정 실패는 PG가 해당 요청의 미승인을 보장하고 더 이상 승인되지 않는다는 명확한 증거가 있는 경우만 분류한다. 타임아웃, 연결 단절, 프로세스 장애, 해석 불가 응답은 UNKNOWN. 비슷한 이름의 오류 코드만 보고 확정 실패를 추정하지 않는다.
- PG가 멱등키와 조회의 의미를 제공하지 않거나 만료된 경우 불확실한 결제를 자동 재전송하지 않는다. 운영 상태 조회/대사로 처리하며 새 결제 주문 차단.
- 늦거나 순서가 뒤바뀐 웹훅: 성공을 실패로 덮어쓰지 않는다. 이미 FAILED로 확정된 요청의 상충 성공이 실제 거래로 검증된 경우 돈을 무시하지 않고 수납 처리와 reconciliation case를 함께 만들고 수집 상태를 정정한다. 추가 결제 중단 및 과납 관리 필요. 정상 전이와 예외 정정을 구분하여 이력을 보존한다.
- 네트워크 호출과 DB TX는 서로 원자적이지 않다. “정확히 한 번 결제”를 보장한다고 주장하지 않고, 내부 반영의 멱등성 및 PG 계약의 안전한 재전송, 불확실성 해소를 설계한다.

### 11.3 경합 시나리오 (필수)

| 시간 | 상황 | 처리 |
| --- | --- | --- |
| t1 | AR B=10,000, 카드 요청 DISPATCHING | 카드 금액 10,000 고정 |
| t2 | 확인된 은행 10,000 입금, 수기 충당 | AR B=0; 새 시도 중단, 이미 송신 가능성이 있는 attempt 추적 유지 |
| t3 | 카드 실제 승인 10,000 및 webhook | receipt 10,000 생성, AR 충당 0, 미충당 10,000 표시 |
| t4 | 운영 승인 후 카드 반환 | refund 예약/확정 및 미충당 잔액 소진 |

정상 경로에서는 출금 직전 미수잔액 확인으로 중복 회수를 최소화하지만 외부에서 독립적으로 실제 돈이 들어오는 경합을 완전히 제거할 수는 없다.

## TD-12. Dunning(미수채권 회수) 및 스케줄러

> **PRD 매칭 코멘트 (TD-12, 직접 연결 11개):**
> - [PRD:R03-03] “기존 회차의 결제 재시도와 다음 회차의 신규 청구를 구분한다. 재시도로 새 채권을 발생시키지 않는다.”
> - [PRD:R03-04] “결제 결과 미확인 상태에서는 실제 승인 여부를 확인한 뒤 후속 결제를 결정한다.”
> - [PRD:R04-01] “결제 실패, 승인 여부 미확인, 일시적 오류, 카드 만료, 한도 초과 등 원인에 따라 후속 업무를 구분한다.”
> - [PRD:R04-02] “재시도 횟수·간격·중단 사유와 결제수단 변경 필요 여부를 회수 정책으로 관리한다.”
> - [PRD:R04-03] “재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다.” — 설계 근거: collection case 상태와 next_attempt_on, attempts_sent 및 worker 업무를 통해 회수 진행을 추적한다.
> - [PRD:R04-04] “고객에게 실패 사실과 납부 또는 결제수단 변경 방법을 안내한다.” — 설계 근거: 카드 만료 안내, 결제수단 교체, 고객 알림의 생성·발송 이력을 정의한다.
> - [PRD:R04-05] “미회수 금액과 납부기한에 따라 연체 여부를 판단한다. 결제 실패 자체를 연체로 보지 않는다.”
> - [PRD:R04-06] “재시도 종료 후 이용정지 또는 해지 여부를 정책에 따라 처리하고 이미 확정된 채권은 별도로 관리한다.”
> - [PRD:R04-07] “완납, 청구 취소, 재시도 정책 중단 등 사유가 발생하면 불필요한 추가 결제 요청을 중단한다.”
> - [PRD:R06-06] “고객에게 전달된 청구·납부 안내 내용과 처리 시점을 확인할 수 있다.” — 설계 근거: notice_key와 통지 스냅샷·발송 상태를 보존한다.
> - [PRD:R10-04] “발생 기간별 회수율과 결제 재시도 성과를 확인한다.”

| PG/업무 분류 | 결정 | 상태 |
| --- | --- | --- |
| definitively declined - transient | next_attempt_on 계산 | WAITING_RETRY |
| limit exceeded (definitive) | 정책 간격 후 재시도/안내 | WAITING_RETRY |
| expired/invalid payment method | 자동 요청 중지, 결제수단 변경. 마지막 재시도일이 지나도 미수가 있으면 이용정지(requirements.md Q46) | NEEDS_METHOD |
| no definitive result | 조회/동일 키 복구, 새 결제 금지 | VERIFYING |
| retry exhausted | 승인된 서비스 제한 정책, 미수 추적 유지 | EXHAUSTED |
| B=0/취소/회수 중단 | PREPARED 작업 취소, 후속 요청 중단 | CLOSED |

- 재시도 횟수는 **첫 요청 이후의 독립적 외부 지급 시도 수**. 통신 재전송, webhook replay, 결과 조회는 소비하지 않는다. 회수를 다시 시작한 뒤에도 횟수는 새로 세지 않고, 추가 청구일이나 재발행일의 결제도 남은 횟수에 든다. 고객이 직접 낸 결제는 세지 않고 자동결제 일정도 바꾸지 않는다(requirements.md Q47). D+일자는 최초 자동결제 예정일(회수를 다시 시작했으면 추가 청구일이나 재발행일)에서 계산하되 결과 미확인으로 지난 시각은 확정 후 다음 유효 슬롯 또는 운영 정책에 따라 재예약.
- 카드 갱신 시 고객 본인/권한을 확인하고 기존 token을 대체; UNKNOWN 전임 시도의 결과를 먼저 확인한다. 대체 카드로 임의 중복 요청 금지.
- 알림: 결제 실패 확정, 카드 변경 필요, 납부기한 경과 및 최종 회수 중단을 업무 이벤트에서 생성. `notice_key = (case_id, policy_step, channel, event_version)` 같은 데이터 키를 사용하고 메시지 스냅샷/발송 상태 기록. 납부기한 경과 안내는 `markOverdue`가 채권과 납부기한마다 한 번 만든다. 추가 청구로 기한이 늦춰지면(DEC-11) 새 기한으로 다시 판단한다. 실패한 안내는 별도 전달 재시도이며 새로운 결제가 아니다.
- 이용정지/해지 자동 명령은 계약 상태 전이 모듈로 보내며 수납·채권 원장은 변경하지 않는다. 연체와 서비스 상태를 각각 표시.
- 작업: `applyScheduledChanges`, `finalizeDueCycles`, `scheduleDueCollections`, `claimPreparedAttempts`, `resolveUnknownAttempts`, `markOverdue`, `refundWorker`, `dispatchOutbox`, `reconcileExternal`, `auditBalances`.
- 스케줄러는 여러 인스턴스 동시 실행을 전제로 row claim/lease와 업무 idempotency key 사용. lease 만료는 기존 요청이 전송되지 않았다는 근거가 아니다. 작업 대상을 작은 단위로 잡고 외부 호출은 락 해제 후 수행한다. 중복 실행 및 프로세스 재시작에도 신규 원본 청구/수납을 중복 생성하지 않는다.

## TD-13. 트랜잭션 경계, 동시성, DB 제약 및 불변식

> **PRD 매칭 코멘트 (TD-13, 직접 연결 19개):**
> - [PRD:R01-07] “과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다.”
> - [PRD:R03-01] “동일한 구독의 청구 회차를 유일하게 식별한다. 날짜 변경만으로 별도 회차가 생성되지는 않는다.”
> - [PRD:R03-02] “동일 회차의 원본 청구는 중복 확정하지 않는다. 적법한 추가 청구·차감·재발행은 기존 청구와 구분한다.”
> - [PRD:R03-03] “기존 회차의 결제 재시도와 다음 회차의 신규 청구를 구분한다. 재시도로 새 채권을 발생시키지 않는다.”
> - [PRD:R03-04] “결제 결과 미확인 상태에서는 실제 승인 여부를 확인한 뒤 후속 결제를 결정한다.” — 설계 근거: 미확인·송신 중인 결제 시도의 동시 활성화를 제한하는 부분 유일 인덱스 및 상태 가드를 둔다.
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.”
> - [PRD:R03-06] “취소 및 재발행이 필요한 경우 원본, 취소 사유, 대체 청구 간 관계를 확인할 수 있다.”
> - [PRD:R03-07] “자동결제와 수기 수납이 경합하여 실제 과납이 발생하면 초과 수납금을 별도 보존하고 정리하도록 안내한다.”
> - [PRD:R04-07] “완납, 청구 취소, 재시도 정책 중단 등 사유가 발생하면 불필요한 추가 결제 요청을 중단한다.”
> - [PRD:R05-04] “한 채권에 여러 수납 거래를 충당하는 부분 수납을 지원한다.”
> - [PRD:R05-07] “잘못 충당한 수납 내역은 사유를 기록하여 취소 또는 재충당할 수 있다.”
> - [PRD:R06-04] “구독 변경, 청구 확정, 결제 결과, 수납, 채권 조정, 완납, 연체 등 업무 결과를 필요한 외부 시스템으로 전달한다.”
> - [PRD:R07-01] “확정 청구 금액은 직접 덮어쓰지 않고 추가 청구 또는 차감 내역으로 정정한다.”
> - [PRD:R07-06] “잘못된 조정 및 상각의 정정, 상각 후 회수는 기존 거래와 연결하여 처리한다.”
> - [PRD:R07-07] “승인 대상 금액 조정·수납 취소·환불·상각은 승인 전후 내역을 구분한다.”
> - [PRD:R08-01] “채권별 최초 발생액, 추가 청구액, 차감액, 유효 충당액, 상각액, 미수잔액을 표시한다.” — 설계 근거: P, A, W, B의 금액 투영 CHECK 및 원장 합 대사로 각 잔액의 정합성을 강제한다.
> - [PRD:R08-02] “각 금액 변동 시점, 거래 유형, 원본 거래 관계, 변동 후 잔액을 조회한다.”
> - [PRD:R08-04] “마감 이후의 정정은 원본 이력을 보존하고 적절한 귀속일과 조정 사유를 확인할 수 있어야 한다.”
> - [PRD:R08-05] “수납 충당액은 확인된 유효 수납금과 회수 가능한 미수잔액을 초과하지 않아야 한다. 초과 금액은 미충당 수납금으로 관리한다.”
>
> **범위 근거:** PRD §12 운영 통제 1~10.

### 13.1 트랜잭션 경계

| TX | 원자적으로 수행할 변경 | 금지 |
| --- | --- | --- |
| TX-CONTRACT | 검증된 term/change, 구독 상태, 적용 이력, outbox | 기존 확정 financial document UPDATE |
| TX-ISSUE | cycle 확정, pricing snapshot, original invoice+lines, AR, movement, audit, outbox | PG 호출 |
| TX-RECEIPT | 외부 거래 dedup, 수납, 유효 충당, paired movements, 잔액, 결제 상태, audit/outbox | 외부 요청 재송신 |
| TX-ALLOCATE | 수납 검증, 모든 대상 채권 AR, allocation, paired movements, 잔액, audit/outbox | 상태만 PAID 지정 |
| TX-ADJUST | 승인/preview 확인, credit/debit, 역충당/역상각, 모든 원장 투영, audit/outbox | 원본 금액 덮어쓰기 |
| TX-PREPARE | AR 잔액 및 기존 attempt 확인, 결제/환불 시도와 송신 작업 저장 | 외부 결제 요청 |
| TX-RESULT | inbox 처리 완료, 외부 확정 결과 dedup, 수납/반환과 원장·상태, audit/outbox | PG 응답 불확실 시 FAILED 확정 |
| TX-MATCH | 수납 소유자 확인/승인 매칭, 증빙/이력 | 이미 유효 충당한 돈의 임의 고객 이동 |
| TX-CLOSE | 마감 승인, 예정되지 않은 처리 확인, 기간 잠금 | 마감 기간의 원본 거래 수정 |

### 13.2 락 정책

- 초기는 **customer financial mutex**(고객별 DB 행을 `SELECT ... FOR UPDATE`)로 해당 고객의 계약·회차 확정·채권·수납 충당·수납금 반환·지급 시도 상태를 직렬화한다. 서로 다른 고객은 병렬 처리 가능. 이 mutex 행은 그 고객의 첫 거래가 만든다. DB 트랜잭션은 READ COMMITTED + 명시적 락 + unique/check 제약을 기본으로 한다.
- 공통 락 순서: (1) 요청 번호(`idempotency_records` INSERT) → (2) 마감 게이트 행(`posting_gate`) 공유락 → (3) 고객 mutex(P0는 한 거래에 한 고객만) → (4) subscription/cycle → AR → receipt → payment/refund → approval (각 타입 내 ID 오름차순).
- 마감 기간 row는 금액 TX가 공유락으로 상태 확인하고 마감 command가 배타적 락을 획득한다. 게이트 범위/인덱스는 기간 중첩 금지 및 정확한 posting_date 조회로 검증한다.
- ID를 읽어 어떤 락이 필요한지 식별할 수 있으나, 락 획득 후 소유자·a/r 관계·잔액·버전·상태를 반드시 다시 읽는다. 알 수 없는 입금은 수납 원본만 생성하고 고객 락 없이 고객/AR를 수정하지 않는다. 고객 귀속은 대상 고객 mutex 후 수납 row를 잠가 소유 미확정 여부 및 잔액 재확인. 수납 고객을 바꾸는 정상 명령은 금지.
- 외부 worker의 lease 및 outbox 상태 claim은 업무 데이터의 직접 금액 수정을 수행하지 않는다. 고객과 금융 상태를 바꾸는 각 처리기는 공통 순서를 다시 적용한다. 금액 트랜잭션이 외부 network I/O를 기다리지 않는다.
- 데드락/lock timeout/serialization retry는 제한된 횟수와 같은 operation_key에 한한다. 비즈니스 버전/잔액 충돌은 자동 의사결정하지 않고 409와 재검토. 고객별 락 병목을 관측하고 실제 수요가 확인되면 AR/receipt 단위 정교화 검토.

### 13.3 핵심 DB 제약 예시 (PostgreSQL 개념 DDL)

전체 마이그레이션 SQL이 아니라 제약 의도를 명확히 하기 위한 코드 조각이다. TD-03의 테이블·칼럼을 먼저 정의하고 적용한다. 확장 및 DB 버전에 따라 migration 테스트를 수행한다.

```sql
-- PRD R03-01: 청구일이 아니라 구독과 회차로 식별
ALTER TABLE billing_cycles ADD CONSTRAINT uq_cycle
  UNIQUE (subscription_id, cycle_number);
ALTER TABLE billing_cycles ADD CONSTRAINT ck_cycle_range
  CHECK (service_start < service_end AND reference_start < reference_end);
-- 유효 회차의 겹침 금지: btree_gist 사용 가능 여부 확인.
-- 대안: 고객 mutex 하에서 전체 기간을 조회/검증 후 확정.
-- EXCLUDE USING gist (subscription_id WITH =,
--   daterange(service_start, service_end, '[)') WITH &&)
--   WHERE (status IN ('PLANNED','FINALIZED'));

-- PRD R03-02: 단 하나의 original 문서 + 회차별 채권 범위
CREATE UNIQUE INDEX uq_original_invoice ON invoices (cycle_id)
  WHERE kind = 'ORIGINAL';
CREATE UNIQUE INDEX uq_replacement_target ON invoices (replaces_id)
  WHERE kind = 'REPLACEMENT';
ALTER TABLE receivables ADD CONSTRAINT uq_receivable_cycle UNIQUE (cycle_id);

-- PRD R08-01, R08-05: 금액 투영의 지역 불변식
ALTER TABLE receivables ADD CONSTRAINT ck_ar_balance CHECK (
  principal_net >= 0 AND allocated_net >= 0 AND written_off_net >= 0
  AND balance >= 0
  AND balance = principal_net - allocated_net - written_off_net
);
ALTER TABLE receipts ADD CONSTRAINT ck_receipt_balance CHECK (
  gross_amount > 0 AND returned_amount >= 0 AND allocated_amount >= 0
  AND refund_reserved_amount >= 0
  AND gross_amount >= returned_amount + allocated_amount + refund_reserved_amount
);

-- PRD R03-05: 업무 명령/경제적 거래/메시지의 ID는 각각 독립
-- requirements.md Q45: 처음 등록은 거래번호마다 하나, 재등록은 취소된 수납마다 하나
CREATE UNIQUE INDEX uq_receipt_txn ON receipts(source, source_account, external_txn_id)
  WHERE replaces_receipt_id IS NULL;
CREATE UNIQUE INDEX uq_receipt_replaces ON receipts(replaces_receipt_id);
-- 지정한 수납이 취소됐고 거래번호가 같은지는 저장할 때 트리거로 확인한다
ALTER TABLE financial_operations ADD CONSTRAINT uq_operation UNIQUE(operation_key);
ALTER TABLE inbox_events ADD CONSTRAINT uq_inbox UNIQUE(source,event_id);
ALTER TABLE idempotency_records ADD CONSTRAINT uq_command UNIQUE(scope,key);
ALTER TABLE payment_attempts ADD CONSTRAINT uq_attempt_no UNIQUE(receivable_id,attempt_no);
ALTER TABLE payment_attempts ADD CONSTRAINT uq_provider_key
  UNIQUE(provider,provider_request_key);

-- PRD R03-03, R03-04: 회수 건은 채권마다 하나(receivable_id PK)이고, 미확인 상태에서는 추가 시도를 막는다
CREATE UNIQUE INDEX uq_unresolved_attempt ON payment_attempts(receivable_id)
  WHERE status IN ('PREPARED','DISPATCHING','UNKNOWN');

-- PRD R08-02: 원장 순서 및 중복 posting 방지
ALTER TABLE receivable_movements ADD CONSTRAINT uq_ar_seq UNIQUE(receivable_id,seq);
ALTER TABLE receipt_movements ADD CONSTRAINT uq_receipt_seq UNIQUE(receipt_id,seq);
```

필수 추가 제약:

- 모든 키 구성 필드는 NOT NULL (명시적 nullable FK 제외). 수납 원본 확인 시 고유 외부 참조 필수. 애플리케이션 DB 계정에는 DELETE를 전혀 주지 않고 UPDATE는 상태와 조회용 잔액 등 정해진 열에만 준다. 금융 원본 및 movement는 추가만 할 수 있다. 확정 문서는 immutable payload와 상태 투영을 분리하거나 trigger/권한으로 보호한다.
- FK는 원본 구독→회차→문서/채권, 수납금→충당→채권, reversal→원거래, operation→movement 연결 검증. FK CASCADE DELETE 금지. 교차 고객/통화 조건은 복합 FK 또는 락 내 검증으로 강제.
- `CHECK`만으로 다른 row 합의 정합성을 보장할 수 있다고 가정하지 않는다. allocation 총합, movement 합, 원본 역거래 한도, replacement 동일 회차/선행 취소 등 교차 row 규칙은 락 아래 검증하고 트랜잭션의 projection 변경 + 정기 독립 대사로 확인한다.
- 원장 row는 `operation_id + posting_role + business_ref` 유일 키(각 operation line에 고유 번호/참조 부여). 같은 receipt/transaction가 다른 이벤트 ID로 들어오는 경우 경제적 유일성 검사. 충돌 시 기존 요청과 금액/통화/고객 등 immutable payload 일치 여부 확인, 다르면 예외 케이스.
- 원장 값의 정수 범위 및 합산 overflow 상한을 application과 DB 제약에 반영. amount=0 movement 생성 금지.
- 조회 인덱스: billing_cycles(status,billing_date), scheduled_changes(status,effective_date), receivables(customer_id,due_date), receivables(due_date) WHERE balance>0, attempts(status,requested_at), collection_cases(next_attempt_on), receipts(customer_id,received_at), movements(receivable_id,posting_date,recorded_at), outbox(status,next_attempt_at 혹은 delivery next_attempt_at); actual query plan으로 검증.

### 13.4 핵심 불변식 (formal specification 후보)

| ID | 항상 성립해야 할 명제 | 보장/검증 |
| --- | --- | --- |
| INV-01 | 같은 (subscription, cycle_number)는 최대 하나; 확정 유효 기간 겹침 없음 | unique, period validation, T-01 |
| INV-02 | 회차당 original<=1, AR scope<=1; 재발행 root 및 이전 취소 연결 | unique, TX-ISSUE/ADJUST, T-06 |
| INV-03 | 계약/정책 변경은 이미 확정된 과거 청구 snapshot/amount 변경 금지 | immutable 문서, T-03 |
| INV-04 | P,A,W,B>=0 및 P=A+W+B | check, TX-ADJUST, T-09/T-11 |
| INV-05 | 수납금 G=R+A_r+U, H<=U, U>=0 | check, paired movements, T-09/T-10 |
| INV-06 | 채권·수납의 allocation 합은 paired movement와 정확히 일치 | TX atomic, T-13/T-14 |
| INV-07 | 동일 외부 거래/operation은 원본 경제적 효과 최대 1회. 취소된 수납의 재등록은 취소된 수납마다 1회(requirements.md Q45) | unique + payload check, T-06/T-07 |
| INV-08 | UNKNOWN 또는 DISPATCHING attempt 존재 시 해당 채권의 새 attempt 금지 | unique + state guard, T-07 |
| INV-09 | 동일 attempt 재전송은 같은 request key와 payload | immutable attempt, T-07 |
| INV-10 | cancel/pause/suspend만으로 P,A,W,B 변화 없음 | 모듈 명령 경계, T-12 |
| INV-11 | 인식 조건 불충족이면 양의 AR 생성 없음 | 지급 의무가 회차 시작에 확정되는 상품만 등록, T-19 |
| INV-12 | 확정 금액 및 원장 entry 수정/삭제 금지; 취소 정정은 연결된 거래 | 권한/append-only, T-11/T-13 |
| INV-13 | 역거래 순누계는 원거래 유효 금액을 초과하지 않음 | original lock/validation, T-13 |
| INV-14 | 구독/수납금/채권은 같은 고객/통화 범위에서만 충당 | FK/guard, T-18 |
| INV-15 | 보호된 업무 DB 커밋에 audit 및 필요한 outbox가 동반; ACK 전 실패로 금액 중복 없음 | 단일 TX, T-20 |
| INV-16 | 동일 기준일·knownAt의 원장 재계산이 집계 금액과 일치 | 조회 검증, T-14 |
| INV-17 | 발행 및 금액 조정은 유효한 정책·승인·권한과 연결 | command gate, T-18/T-19 |

형식 검증 대상: cycle issue race, payment UNKNOWN/retry/late success 및 manual receipt race, credit/allocate/refund concurrency. TLA+ 상태 변수 후보 `Cycles, Original, Principal, Applied, WrittenOff, Receipts, ReturnReserved, Attempts, SeenTxn, SeenOps`, 전이 `Finalize, Prepare, Dispatch, Timeout, Confirm, RecordReceipt, Allocate, Unallocate, Adjust, WriteOff, RefundReserve, RefundConfirm`. bounded model에서 INV-01/02/04/05/06/07/08/10 검증. 외부 시스템이 항상 응답한다는 가정 없이 safety 증명을 우선하며 liveness(회수 진행)는 외부 결과 제공 및 worker fairness 조건부로만 검증한다. 이 문서에서는 TLC를 실행했거나 코드와 명세 일치를 검증했다고 주장하지 않는다.

## TD-14. REST API, 권한, 승인, 운영 화면 계약

> **PRD 매칭 코멘트 (TD-14, 직접 연결 19개):**
> - [PRD:R01-01] “운영자는 요금제 명칭, 서비스 제공 조건, 가격, 과금 주기를 등록하고 판매 상태를 관리할 수 있다.”
> - [PRD:R01-04] “구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다.”
> - [PRD:R01-06] “금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다.”
> - [PRD:R01-08] “변경 전후 조건, 적용일, 처리일, 처리자, 변경 사유를 확인할 수 있다.” — 설계 근거: audit_logs와 승인 계약에 actor, reason, before/after, effective date를 포함한다.
> - [PRD:R02-03] “결제 예정일을 변경하는 업무와 이용기간 자체를 변경하는 업무를 구분한다.”
> - [PRD:R02-08] “고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다.”
> - [PRD:R04-03] “재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다.”
> - [PRD:R04-04] “고객에게 실패 사실과 납부 또는 결제수단 변경 방법을 안내한다.”
> - [PRD:R05-02] “입금일, 입금자, 거래 식별 정보, 실수납액, 수납수단 및 증빙을 확인한다.”
> - [PRD:R05-03] “수납 담당자는 확인된 입금을 특정 청구 또는 채권에 수기로 충당하고 처리자·사유를 기록한다.”
> - [PRD:R05-05] “한 입금으로 여러 채권을 회수할 경우 충당 금액과 충당 순서를 확인한다.”
> - [PRD:R05-08] “유효 수납액과 채권 잔액에 근거하여 미납·부분 수납·완납 여부를 판단한다. 운영자가 상태값만 임의 변경하여 완납 처리할 수 없다.”
> - [PRD:R06-02] “고객별 구독 상태와 모든 회차의 청구 예정액·확정액·회수액·미수잔액을 함께 조회한다.”
> - [PRD:R06-03] “주요 조건 및 거래 변경 시 변경 전후 값, 적용 시점, 처리자, 사유 및 승인 이력을 보존한다.” — 설계 근거: 감사·승인 내역에 이전/이후 값, 적용일, 사유, 처리자 및 승인자 연결을 보존한다.
> - [PRD:R07-05] “회수 불가능 채권은 승인된 사유에 따라 상각한다. 원래 채권과 회수·상각 내역은 보존한다.”
> - [PRD:R07-07] “승인 대상 금액 조정·수납 취소·환불·상각은 승인 전후 내역을 구분한다.”
> - [PRD:R09-03] “대사 차이별 담당자, 원인, 확인 상태, 조치 내역을 관리한다.”
> - [PRD:R10-01] “구독 상태, 회차, 채권 상태, 기간, 결제수단, 담당자 등의 조건으로 조회한다.” — 설계 근거: 운영 목록 API의 권한 범위, 필터, 정렬, 페이지네이션을 정의한다.
> - [PRD:R10-05] “요약 지표에서 해당 고객 및 회차의 거래 상세로 이동하고 조회 결과를 업무용 자료로 내보낼 수 있다.”
>
> **범위 근거:** PRD §2, §8, UAT-18.

### 14.1 API 규칙

- 모든 mutation은 명시적 업무 command API. 일반적인 PATCH status, PUT amount, DELETE invoice 금지.
- 변경 command에 `Idempotency-Key` 및 `expectedVersion`(또는 If-Match) 사용. `scope=처리자 ID`이고, 거래 유형·고객·발생일·사유·요청 내용을 정규화한 해시를 저장한다. 같은 key/payload는 기존 결과, 같은 key/다른 payload는 409 IDEMPOTENCY_CONFLICT. 저장 및 업무 효과는 같은 TX. 영구 경제적 효과는 idempotency 기록 보존 기간과 무관하게 natural business ID/operation key로 보호.
- list는 sort key+ID cursor 기반 페이지네이션 및 권한 범위. 금액과 상태, 기준일·knownAt, source reference 반환. 운영 리스트의 집계 금액과 상세 원본 연결.
- 고객 API는 인증 주체에서 customer_id 도출. 운영 API에서 고객 조회 및 금융 명령 권한(역할+고객 관할)을 명시적으로 검증. 보안상 검증되지 않은 고객 식별자를 바로 신뢰하지 않는다.

| Method/Route (예시) | 명령/반환 | 담당 |
| --- | --- | --- |
| POST /admin/plans | 요금제 등록 | TD-04 |
| POST /admin/plans/{id}/versions | draft version 등록 | TD-04 |
| POST /admin/plan-versions/{id}/publish | 발행/승인된 유효일 | TD-04 |
| POST /admin/policy-versions/{id}/publish | schema 검증/발행 | TD-04 |
| POST /subscriptions | 본인 구독 계약 생성 | TD-05 |
| GET /subscriptions/{id} | 계약/이용권/변경 예약/다음 청구 | TD-05/06 |
| POST /subscriptions/{id}/changes/preview | 요금제·anchor·pause·cancel 등의 변경 예상 line/digest | TD-04/06/07 |
| POST /subscriptions/{id}/changes | 적용/예약, preview digest | TD-04/05 |
| POST /subscriptions/{id}/changes/{changeId}/cancel | 예약 취소 | TD-04 |
| GET /subscriptions/{id}/changes/{changeId}/preview | 보류된 변경을 지금 적용할 때의 예상 결과/digest | TD-04 |
| POST /subscriptions/{id}/changes/{changeId}/reconfirm | 보류된 변경을 다시 확인받아 바로 적용. preview digest, 운영자의 요금제 변경은 증빙 필수 | TD-04/05 |
| GET /subscriptions/{id}/cycles | 회차 및 각 forecast/issued/settled/outstanding | TD-06/08 |
| GET /admin/receivables?customerId=&asOfDate=&knownAt= | 필터 및 채권 합계 | TD-09/16 |
| GET /admin/receivables/{id}/movements | 원장 상세/거래 후 잔액 | TD-09 |
| POST /admin/receivables/{id}/adjustments/preview | 조정 금액·충당 취소·잔액 예상 | TD-09 |
| POST /admin/receivables/{id}/adjustments | 감액/추가/취소/재발행 승인 요청 | TD-08/09 |
| POST /admin/receivables/{id}/writeoffs | 상각 승인 요청 | TD-09 |
| POST /admin/receipts | 입금 확정 또는 증빙 확인 케이스 생성. 취소된 수납을 지정하면 재등록 | TD-10 |
| POST /admin/receipts/{id}/match | 미확인 고객 수납 매칭 | TD-10/16 |
| POST /admin/receipts/{id}/allocations | 복수 채권에 금액 명시 | TD-10 |
| POST /admin/allocations/{id}/reverse | 충당 취소 신청 | TD-10 |
| POST /admin/receipts/{id}/refunds | 환불 승인/비동기 예약 | TD-10/11 |
| POST /admin/refunds/{id}/manual-result | 담당자가 송금한 환불의 거래번호·증빙 또는 실패 사유 등록 | TD-10 |
| POST /admin/receipts/{id}/reversal | 잘못 등록한 입금의 취소 승인 요청 | TD-10 |
| POST /admin/receipts/{id}/held-returns/{returnTxnId}/resolution | 반영하지 못한 차지백의 반영 또는 차단 해제 승인 요청 | TD-10 |
| POST /admin/receivables/{id}/lost-payments | 복원으로 사라진 결제를 결제사에서 조회해 수납 등록 | TD-11/17 |
| POST /admin/approvals/{id}/decide | 승인/거부, 변경 digest 일치 | TD-14 |
| POST /receivables/{id}/payments | 권한 있는 직접 납부 의사 | TD-11 |
| POST /payment-methods | PG token 등록/교체 | TD-11/12 |
| GET /admin/dunning-cases | 실패/미확인 원인 및 재시도/안내 | TD-12 |
| POST /admin/dunning-cases/{id}/retry | 정책 검증 후 진행 | TD-12 |
| POST /webhooks/pg/{provider} | 서명 검증 후 durable inbox 수신 | TD-15 |
| GET /admin/reconciliation-cases | 대사 차이/담당 상태 | TD-16 |
| GET /admin/reports/aging?asOfDate=&knownAt= | 채권 연령 및 상세 기준 | TD-16 |
| GET /me/billing-summary | 본인 구독, 청구 예정/확정, 납부/미수·수단 | TD-14/16 |

운영 예약 적용, 청구 확정, 수기 확인 등의 background 명령은 외부 공개 API 없이 worker application command로도 실행할 수 있다.

**예시 — 수납 충당 요청 ([PRD:R05-03/05]):**

```json
{
  "expectedVersion": 4,
  "reason": "은행 입금 대조 완료",
  "allocations": [
    {"receivableId": "uuid-ar-1", "amountMinor": 6000, "currency": "KRW"},
    {"receivableId": "uuid-ar-2", "amountMinor": 3000, "currency": "KRW"}
  ]
}
```

필요한 대상 AR version도 preview/request에 포함하거나 서버가 고객 락 안에서 유효 잔액을 검증한다. 201 receipt/allocation operation result 또는 비동기 승인 202 및 request ID. 반환값은 command 결과 및 각 AR balance, receipt U/V, version. 에러 예: 400 INVALID_POLICY, 403 FORBIDDEN, 404 NOT_FOUND, 409 PREVIEW_STALE/BALANCE_CHANGED/ACTIVE_ATTEMPT/IDEMPOTENCY_CONFLICT, 202 RESULT_PENDING은 결제 성공이 아니다.

### 14.2 역할/승인 및 감사

| 역할 | 권한 |
| --- | --- |
| CUSTOMER | 본인 계약 및 결제수단 조회/변경, 납부 request |
| CATALOG_OPERATOR | 요금제/정책 draft, 발행 권한은 분리 가능 |
| SUBSCRIPTION_OPERATOR | 구독 preview/예약/변경 및 취소 |
| COLLECTION_OPERATOR | 미수 조회, 확인 증빙 등록, 충당, 재시도 요청 |
| SUPPORT_READONLY | 제한된 고객별 상태 및 마스킹된 이력 |
| FINANCE_OPERATOR | 조정·환불·수납 취소·상각 요청, 송금한 환불의 결과 등록, 반영하지 못한 차지백의 처리 요청, 복원으로 사라진 결제의 등록, 대사 |
| APPROVER | 승인 범위 내 검토·승인. 자기 요청 승인 금지 |
| SYSTEM_WORKER | 특정 command allowlist, 별도 인증 주체·audit actor |

ApprovalRequest는 제안 업무, 요청할 때 본 금액과 잔액(`observed_state`), 요청자, 승인자, 사유를 보존한다. 상태는 PENDING → APPROVED | REJECTED | CANCELLED | STALE, APPROVED → EXECUTED | STALE. 승인 실행과 업무 거래 기록을 원자 처리하고, 승인만으로 돈이 반환되었다고 표시하지 않는다. 승인할 때와 실행할 때 근거를 다시 읽고, 요청 이후 금액이나 잔액이 바뀌었으면 STALE로 끝낸다. STALE은 되살리지 않고 새로 요청한다. 동일 승인 중복 실행 방지.

감사 내역은 변경 전후 값, effective/recorded date, actor, 사유, correlation/operation/approval ID를 기록한다. 민감 정보 마스킹, 증빙 접근 권한, 조회 감사, 보존기간을 조직 정책에 따라 확정한다. 원래 거래 이력을 지우지 않고 실수 정정은 append-only.

## TD-15. 외부 연동, Outbox/Inbox, 이벤트 전달

> **PRD 매칭 코멘트 (TD-15, 직접 연결 6개):**
> - [PRD:R03-05] “동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다.”
> - [PRD:R04-04] “고객에게 실패 사실과 납부 또는 결제수단 변경 방법을 안내한다.”
> - [PRD:R06-04] “구독 변경, 청구 확정, 결제 결과, 수납, 채권 조정, 완납, 연체 등 업무 결과를 필요한 외부 시스템으로 전달한다.”
> - [PRD:R06-05] “외부 업무 전달이 실패하거나 확인되지 않으면 담당자가 진행 상태와 사유를 확인하고 후속 조치를 수행한다.”
> - [PRD:R06-06] “고객에게 전달된 청구·납부 안내 내용과 처리 시점을 확인할 수 있다.”
> - [PRD:R09-02] “누락, 중복, 금액 불일치, 시점 차이, 고객 미매칭 등 차이 유형을 확인한다.”

### 15.1 이벤트 계약

```json
{
  "eventId": "uuid",
  "type": "ReceivableSettled",
  "schemaVersion": 1,
  "aggregateType": "Receivable",
  "aggregateId": "uuid-ar",
  "aggregateSequence": 7,
  "occurredAt": "2028-02-29T00:00:00Z",
  "correlationId": "uuid-business-operation",
  "payload": {
    "customerId": "uuid-customer",
    "cycleId": "uuid-cycle",
    "amountMinor": 10000,
    "balanceMinor": 0,
    "currency": "KRW",
    "closureReason": "PAID"
  }
}
```

| Domain event | 발행 사실 | 수신 대상 후보 |
| --- | --- | --- |
| SubscriptionChanged, EntitlementChanged | 계약/이용권 효력 변경 | 서비스/권한 |
| InvoiceIssued, InvoiceAdjusted, InvoiceVoided | 원본/조정 문서 확정 | 고객 알림, ERP adapter |
| ReceivableOpened, ReceivableAdjusted | 유효 채권 발생/조정 | 채권 리포트, ERP |
| PaymentSucceeded, PaymentFailed, PaymentUnknown | 확인된 결제 상태 / 불확실 상태 | 회수 운영, 알림 룰 |
| ReceiptRecorded, ReceiptReturned | 수납 및 반환 확정 | 수납 확인, 재무 |
| AllocationApplied, AllocationReversed | 충당/취소 확정 | AR/재무 |
| ReceivableSettled, ReceivableReopened | 잔액 0 전환 및 재발생 | 운영, ERP |
| ReceivableOverdue, ReceivableWrittenOff | 연체/상각 | 회수 및 리포트 |
| NotificationDelivered/Failed | 안내 전달 결과 | 운영 모니터링 |

금액·상태 전이는 원장/계약 자체의 사실을 기록하고, 외부에서의 회계 분개/계정 매핑은 별도 어댑터 계약으로 승인한다. P0는 이벤트 구조, 알림, 검증 가능한 기본 외부 전달; P1은 실제 ERP 매핑 확대.

### 15.2 전달 및 수신 규약

- Transactional Outbox: 거래 실행기가 업무 원본·movement·event row와 destination별 전달 row를 같은 TX에 커밋. 별도 dispatcher가 전달 row를 lease로 claim; 성공 ACK 전 죽을 수 있어 재전송 허용(at-least-once). Outbox 이벤트 ID는 재전송할 때 동일.
- `RECEIVABLE_SETTLED`와 `RECEIVABLE_REOPENED`는 거래의 처음과 마지막 잔액을 비교해 채권마다 한 번만 만든다. 충당을 풀고 감액하는 거래처럼 중간에만 잔액이 생겼다 없어지면 만들지 않는다.
- 이벤트의 대표 금액은 `amountMinor`, 반영한 뒤의 미수잔액은 `balanceMinor`이며 원 단위 정수다. `RECEIVABLE_ADJUSTED`의 `amountMinor`는 미수잔액의 변화이고, `adjustment`로 추가 청구·감액·감액 정정·취소·재발행·상각 취소를 구분한다.
- 채권이 상각으로 끝난 `RECEIVABLE_SETTLED`는 외부 시스템에만 전달하고 고객에게는 안내하지 않는다(requirements.md Q40).
- 이벤트 순서는 `position`으로 정한다. 고객 락 아래에서 넣으므로 같은 고객의 이벤트는 저장된 순서대로 커진다. 수신자는 eventId 중복 제거; 낮은 position 무시만으로 금융 거래를 누락하지 않고 필요한 순서/간격 확인 및 재조회. 비즈니스 projection에는 position, 거래 원장은 event/op natural key 기반.
- 시스템별 destination 상태 PENDING/ACKED/DEAD/HANDLED. 전송 중은 lease로, 재시도 대기는 PENDING과 다음 시도 시각으로 나타낸다. HANDLED는 담당자가 사유를 적고 끝낸 것이다. 재시도 간격, 오류, 다음 시도 시각, 운영 재처리 기록. DEAD는 금액 롤백을 의미하지 않는다. 운영자가 원 event ID로 재전송.
- 외부 webhook: TLS, PG 계약에 따른 서명·원문 body 검증, replay 허용 시간 등 검증, payload hash/증빙 보존(민감 정보 보호). 검증 후 inbox 저장 커밋 전에 성공 응답 금지. 검증 실패는 별도 기록하되 금융 반영 금지. durable 수신 ACK 이후 business processing 비동기 가능.
- 동일 external event ID로 내용이 바뀌면 보안/대사 case. 결과가 먼저 도착하거나 일치하는 attempt가 없으면 orphan 이벤트로 남기고 PG 조회, 원 식별자 매칭 후 처리. 이벤트 ID가 다르더라도 실거래 참조로 dedup.
- 이벤트 전달 메시지에 카드 token/보안코드/과도한 개인정보를 넣지 않는다. 외부 소비자가 같은 금액 효과를 중복 반영하지 않을 수 있는 idempotency/조회 인터페이스 계약을 정의한다.

## TD-16. 대사 및 운영 조회 모델

> **PRD 매칭 코멘트 (TD-16, 직접 연결 21개):**
> - [PRD:R02-01] “이용 시작일·종료일, 청구일, 납부기한, 자동결제 예정일, 실제 납부일을 구분하여 표시한다.”
> - [PRD:R02-08] “고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다.”
> - [PRD:R04-03] “재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다.”
> - [PRD:R04-05] “미회수 금액과 납부기한에 따라 연체 여부를 판단한다. 결제 실패 자체를 연체로 보지 않는다.”
> - [PRD:R05-02] “입금일, 입금자, 거래 식별 정보, 실수납액, 수납수단 및 증빙을 확인한다.”
> - [PRD:R05-06] “고객 일치 여부가 불명확한 입금 또는 과납액은 미충당 수납금으로 관리한다.”
> - [PRD:R06-01] “구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다.”
> - [PRD:R06-02] “고객별 구독 상태와 모든 회차의 청구 예정액·확정액·회수액·미수잔액을 함께 조회한다.”
> - [PRD:R06-06] “고객에게 전달된 청구·납부 안내 내용과 처리 시점을 확인할 수 있다.”
> - [PRD:R08-01] “채권별 최초 발생액, 추가 청구액, 차감액, 유효 충당액, 상각액, 미수잔액을 표시한다.”
> - [PRD:R08-03] “특정 기준일의 채권 잔액 및 거래 내역을 확인한다.”
> - [PRD:R09-01] “결제 내역, 은행 입금 내역, 결제 취소·환불 등 외부 자료와 내부 거래를 비교한다.”
> - [PRD:R09-02] “누락, 중복, 금액 불일치, 시점 차이, 고객 미매칭 등 차이 유형을 확인한다.” — 설계 근거: PG·은행·환불·원장·ERP 대사의 차이 유형과 비교 기준을 정의한다.
> - [PRD:R09-03] “대사 차이별 담당자, 원인, 확인 상태, 조치 내역을 관리한다.” — 설계 근거: ReconciliationCase 상태, 담당자, 차이금액, 조치 이력 및 승인된 정정 참조를 정의한다.
> - [PRD:R09-04] “카드 승인과 결제사 정산금 입금을 구분한다. 정산 시점·수수료 차이를 고객의 미수금과 혼동하지 않는다.”
> - [PRD:R09-05] “채권 현황과 외부 회계 자료를 기준일별로 비교하고 필요한 내역을 조회·내보낼 수 있다.” — 설계 근거: 외부 회계 자료와 posting date/operation 기준으로 대조하고 조회·내보내기를 제공한다.
> - [PRD:R10-01] “구독 상태, 회차, 채권 상태, 기간, 결제수단, 담당자 등의 조건으로 조회한다.”
> - [PRD:R10-02] “발생 채권, 회수액, 미수잔액, 연체액, 상각액, 미충당 수납금을 구분하여 제공한다.”
> - [PRD:R10-03] “납부기한 기준으로 미도래·1~30일·31~60일·61~90일·90일 초과 등의 연체 기간별 잔액을 제공한다.”
> - [PRD:R10-04] “발생 기간별 회수율과 결제 재시도 성과를 확인한다.”
> - [PRD:R10-05] “요약 지표에서 해당 고객 및 회차의 거래 상세로 이동하고 조회 결과를 업무용 자료로 내보낼 수 있다.”
>
> **범위 근거:** PRD §11 성과 측정 기준.

### 16.1 대사 범위

| 대사 종류 | 기준 키와 차이 | 운영 조치 |
| --- | --- | --- |
| PG 결제 내역 ↔ payment_attempt/receipt | provider/merchant/request/transaction ID, 상태, gross 원금 | 승인 누락, 중복, 금액 불일치, UNKNOWN 조회 |
| 은행 입금 ↔ receipt | 은행/계좌/거래 고유 참조, 실입금액 | 고객 미확인, 증빙 부족, 누락 |
| PG 환불/차지백 ↔ refund/receipt movement | 원 결제 ID, 실제 반환 거래 ID/금액 | 반환 확인/노출, 잘못된 충당 조사 |
| PG 정산 내역 ↔ 외부 정산 참조 | settlement batch, gross - fee - adjustments = net (각 항목 확인) | 수수료 차이·정산 시차를 별도 처리 |
| AR/수납 보조원장 ↔ 투영 | entity ID, 기준일 및 movement 합 | 내부 불일치 사건 및 업무 중단 |
| 보조원장 ↔ ERP | posting date, operation/line key, 금액, 조정/상각 종류 | 회계 업무 담당자가 원본 근거로 조치 |

P0: 외부 거래 고유 참조 조회, 증빙 확인/수기 매칭, 차이 case 등록 및 기본 검토. P1: 외부 명세 일괄 가져오기, 자동 후보 매칭, 집계 대사/ERP 연동. 자동 매칭은 외부 고유키 우선, 금액·일자·입금명 유사성은 후보 제시일 뿐 자동 확정 근거로 사용하지 않는다.

복원 뒤 대조에서는 외부에만 있는 카드 결제가 수납으로 등록돼야 그 누락 차이를 종료할 수 있다(requirements.md Q48). 담당자(R10-01)로 거르는 조회는 다음 출시에 넣는다(Q52).

`ReconciliationCase` 상태 OPEN → INVESTIGATING → RESOLVED / IGNORED_APPROVED. 다름을 무시한 경우도 승인 근거, 담당자, 차이금액 및 조치 이력 보존. 원 금융 데이터 직접 수정 대신 TD-09/10의 승인된 정정 명령을 참조한다.

예: 고객 카드 10,000원 납부, PG 수수료 300원, 은행 실제 PG 정산 9,700원. 고객 채권 회수액은 유효 수납 10,000원 기준이며 300원은 고객 미수금이 아니다. 정산 계정 또는 비용 처리는 회계 시스템의 정책 범위다.

### 16.2 읽기 모델 및 운영 화면

| 조회 모델 | 주요 컬럼/기준 |
| --- | --- |
| PlanAdminView | version/effective date/sales scope, 등록 및 예약 상태 |
| SubscriptionDetail | 계약 상태, 유효 term, entitlement, 적용 예약, 청구 예정/확정 회차 |
| CycleDetail | service interval, bill/due/collection dates, original/adjustments, snapshot breakdown |
| ARList/ARDetail | P, A, W, B, due, overdue, closeReason, 원장 및 원본 문서 |
| CollectionQueue | B, 결제 결과 및 원인, attempt, 다음 시도, 수단 변경, 통지 |
| ReceiptDetail | G,R,A_r,U,H,V, 증빙·충당·취소·반환 내역 |
| AdjustmentApproval | before/after 금액, 충당취소·상각취소, 상태·승인 |
| ReconciliationList | external/internal reference, status, 차이, 담당자, 조치 |
| CustomerBilling | 본인 계약/다음 회차/확정 청구/유효 수납/미수/결제수단 |
| AuditView | 업무 상태/조건 변경 before/after, actor, 원 operation |

- 현재 화면은 같은 TX에서 갱신되는 projection 또는 JOIN을 사용. 고객 조회에서 예정 청구액과 확정 채권 합계 분리. 보고서 P1의 비동기 read model은 watermark/기준시점을 노출하며 금융 판단이나 새로운 충당의 원천으로 사용하지 않는다.
- 운영 조회는 마감일·knownAt와 동일 조건의 원장 집계 비교. 상세 행 및 aggregate의 currency/기준시점 일치. CSV 내보내기 및 조회 시 민감한 정보 마스킹/권한/다운로드 감사.
- 운영 담당자가 직접 상태를 변경하는 화면은 명령과 preview를 수행할 뿐, projection을 직접 고치는 API를 사용하지 않는다.

### 16.3 KPI/채권 연령 산식


- 기준 D에서 B(D, knownAt)>0인 AR만 aging에 포함. 현지 `age = days(due_date,D)`; age<=0 기한 내, 기타 1~30, 31~60, 61~90, 91+로 배타 분류. 각 구간 B의 합은 해당 기준 전체 B와 같음.
- 발생 코호트별 회수율 = 동일 최초 발생 기간의 A(기준일) / 해당 코호트의 P(기준일). 표에 W와 B를 함께 노출하고 상각을 실제 회수로 분류하지 않는다. P=0이면 비율 N/A. 취소·추가 청구 효과의 기준을 버전/기간과 함께 표시. 당월 수납액(현금 흐름)과 당월 발생 채권의 회수액은 서로 다른 지표.
- 연체율 = 연체 B / 전체 B (분모 0 N/A). 재시도 성공률은 정의된 관찰 기간 내 재시도 대상 case의 성공 건수 / 재시도 대상 case 수. 별도 attempt 성공률과 혼용하지 않는다.
- 청구 오류율(정상 변경 제외)은 correction reason의 오류 여부로 집계. 중복 원본 청구/수납 반영 건수, 실제 과납 건수, 운영 설정 처리율, 처리 시간, 미충당 잔액 및 대사 미해결액/건수도 별도 추적.

## TD-17. 비기능 요건, 장애 운영 및 검증 관측성

> **PRD 매칭 코멘트 (TD-17, 직접 연결 3개):**
> - [PRD:R06-05] “외부 업무 전달이 실패하거나 확인되지 않으면 담당자가 진행 상태와 사유를 확인하고 후속 조치를 수행한다.”
> - [PRD:R08-03] “특정 기준일의 채권 잔액 및 거래 내역을 확인한다.” — 설계 근거: 기준일·Clock을 명시한 검증과 복구 시 금융 내역 대사 규칙으로 과거 잔액의 재현성을 보조한다.
> - [PRD:R08-04] “마감 이후의 정정은 원본 이력을 보존하고 적절한 귀속일과 조정 사유를 확인할 수 있어야 한다.” — 설계 근거: 정정 근거의 로그·감사 및 복원 시 대사 규칙으로 마감 이후 원본 보존과 추적성을 보조한다.
>
> **범위 근거:** PRD §11 성과 측정, §12 개인정보·결제 정보 접근 제한 및 예외 조사 근거 보존.

- 금액 정합성은 성능보다 우선. 중복 원본 생성 및 중복 금융 반영 0건, 불변식 위반 0건(정확성 목표). 트래픽, SLO 및 허용 지연 숫자는 실제 운영량 파악 전 미확정(DEC-OPEN); 초기 부하 시험 결과로 확정한다.
- 시간·상태 제어: injected Clock/BusinessCalendar; 테스트에서 윤년·월말·마감·동시간 요청을 재현. scheduler의 timezone과 업무 날짜는 명시적으로 고정. 전산 시각/표시 시각 혼용 금지.
- Observability: operation_id, correlation_id, cycle_id, AR id, provider request/transaction ID의 안전한 참조로 structured logs, trace. 민감 token·원 webhook 원문을 로그로 노출하지 않는다. Metrics: 청구 확정 수/처리 지연, idempotency 충돌, UNKNOWN age/count, outbox lag, webhook failure, allocation conflict, unapplied amount, lock contention, reconcile mismatch.
- Alert: UNKNOWN/미전달 aging, 중복 경제 거래 payload mismatch, 원장 projection 불일치, 청구 worker 정체, 장기 미충당/미해결 대사. 실제 경보 임계치는 부하 측정 및 운영팀 승인.
- 장애 복구 runbook: (1) 작업 ID와 실제 외부 거래 조회 (2) 발행/수납/충당의 DB 커밋 확인 (3) 같은 operation/event/request ID로 안전하게 재처리 (4) 확정 여부가 모호한 외부 결제를 자동 재전송하지 않음 (5) 대사 및 영향 확인 (6) 사유/승인 남김.
- 백업/복원은 원장, 금융 idempotency, inbox/outbox 및 증빙 참조를 함께 복원. 복원 후 PG/은행과 대사하고 외부 작업을 확인하기 전 자동 요청 재활성화 금지. 복원할 때 DB 밖의 설정인 복구 번호(`RECOVERY_EPOCH`)를 먼저 올린다. DB에 저장된 번호와 다르면 결제·환불 요청이 막히고, 대조를 끝낸 뒤 사람이 켜야 풀린다. 복원으로 사라진 카드 결제는 재무 담당자가 결제사에서 조회해 확인한 뒤 수납으로 등록하고, 등록하지 않은 결제가 남아 있으면 대조를 끝낼 수 없다(requirements.md Q48). 채권까지 사라져 새 번호로 다시 만들었으면 새 채권을 지정하고 증빙을 남겨 등록한다. 시도의 요청 번호는 옛 번호 그대로 저장하고, 옛 번호의 채권이 남아 있으면 거부한다(Q56). 이 설정이 없으면 애플리케이션이 시작되지 않는다. RPO/RTO는 승인 과제.
- 접근 통제: service account 최소 권한, 비밀정보 별도 저장, 결제/환불 액션 권한 분리, 마스킹, 기록 보존정책 및 제한된 증빙 접근. 운영 인증 수단·감사 보존기간은 실제 조직 정책 확인.
- 기술적 확장: DB migration 버전 관리, additive schema/event 변경 우선, backward-compatible consumer 계약. 신규 PG/은행은 adapter 추가; 새 과금 정책은 PricingEngine의 명시적 정책 버전으로만 추가.
- 대안 검토: MSA는 결제/채권 분리 확장에는 이점이 있지만 분산 트랜잭션 및 대사 부담을 유발한다. 전체 event sourcing는 replay와 이벤트 버전 부담이 높으므로 P0는 금융 append-only subledger + 현재 상태 projection + outbox로 한정한다.

## TD-18. 개발 테스트 전략 및 출시 게이트

> **PRD 매칭 코멘트 (TD-18, 검증 추적):** 67개 상세 요구사항의 검증 연결은 부록 A의 기술 테스트 열을 기준으로 이 절의 T-01~T-20과 대응한다. 구현 설계 열에는 TD-18을 중복 기입하지 않는다.
>
> **범위 근거:** PRD §9 UAT-01~18 전체, §10 MVP 및 운영 확장, §12 필수 운영 통제. 아래 테스트는 기획서 시나리오의 개발 검증 ID이며 실제 실행 결과가 아니다.

### 18.1 테스트 명세

| ID | 시험 조건/실행 | 기대 결과 | PRD |
| --- | --- | --- | --- |
| T-01 | 1/31 anchor의 평년/윤년, 동일 cycle 중복 생성 경쟁, 월 경계 | 2/28(29)→3/31, 유효기간 무중복 | UAT-01, R02-02, R03-01 |
| T-02 | 지급일 변경 vs anchor 변경, stub, 예약 취소, pause/resume, 변경과 청구 스케줄 경합, 지급일을 납부기한 당일과 그 뒤로 변경 | 기존 회차/확정 snapshot 불변, 납부기한 뒤로는 거부, 예약 효력 순서, 기간·예정액 정확 | UAT-02, R01-04/05, R02-03 |
| T-03 | 월 1만원→1.2만원 신규 가격만 적용, existing term/policy 그대로, preview stale, 보류된 예약의 재확인과 취소 | 신규/기존 금액 분리, 과거 금액 재현, 409, 재확인 전 미적용, 재확인 뒤 밀린 회차에 새 조건 적용 | UAT-03, R01-02/06/07 |
| T-04 | 30일 15일 잔여 업그레이드, 28/29/31일, 반복 변경/감액, 부분 epoch 배분, 기한 전·기한 후 완납·기한 후 미수 상태의 업그레이드 | 차액 2,500, 정확한 분모·round, 원 line 초과 차감 없음, 기한 후 완납이면 7일 뒤로 연장, 미수가 있으면 납부기한과 연체 유지 | UAT-04, R02-04/05/07 |
| T-05 | 할인 순서, 상한, 0원, 첫 N회, 실패·skip·재발행 | 7,000/7,200, 할인 상한, ordinal 단일 소비 | UAT-05, R02-06 |
| T-06 | N개 동시 finalize, 장애 후 동일 요청 재시도, 원본 취소/대체와 중복 확정 | 원본/AR scope 1개, 원가 불변, 대체 chain 및 이력 | UAT-06/15, R03-01/02/06 |
| T-07 | PG 성공 응답 유실, UNKNOWN 재조회, 동일 키 재전송, 중복/순서 뒤바뀐 webhook, worker crash, 복원으로 사라진 결제의 등록(채권까지 사라진 경우 포함) | 새 시도 차단, 확정 거래 한 번 수납, 상충 결과 별도 case | UAT-07, R03-03/04/05 |
| T-08 | 카드 만료, 한도 초과, 일시 장애, 만료된 retry 일정, 수단 교체, 알림 실패, 완납 뒤 업그레이드나 재발행으로 회수 재시작, 수단을 바꾸지 않은 채 마지막 재시도일 경과, 고객 직접 납부 | 정책별 회수/알림, 통신 재전송과 직접 납부는 횟수 제외, 재시도일이 모두 지나면 이용정지, 완료 후 중지, 재시작 뒤에도 총 횟수 한도 유지 | UAT-08, R04-01~07, R06-06 |
| T-09 | 카드 6,000+은행 2,000+추가 3,000을 10,000 AR에 충당, 여러 AR 배분 | B 0, U 1,000, 두 원장 충당 일치 | UAT-09, R05-01~06 |
| T-10 | 10,000 카드 DISPATCHING 중 은행 전액 입금, 이후 승인 | 새 결제 금지, 카드 실제 수납 보존, U 10,000 | UAT-10, R03-07 |
| T-11 | 납부 10,000 후 3,000 감액→반환, 환불 UNKNOWN/확정, 실패 확정 뒤 성공, 강제 차지백, 반영하지 못한 차지백의 승인 처리 | 조정 P=7,000, 반환 후 B=0, pending 예약 및 재발생 구분 | UAT-11, R07-01~04 |
| T-12 | 미납 해지, 이용정지, 감액·취소·상각 뒤의 정지 해제, contract-only 전이 | 미래 청구 중단, 현재 AR 변동 없음, 회수 계속 | UAT-12, R04-06, R06-01 |
| T-13 | 충당 4,000 취소/재충당, 역거래 2회 경합, 상각취소 후 회수, 감액 정정 | A/B/U 및 유효 original effect 일치, 초과 취소 거부 | UAT-13/17, R05-07, R07-05/06 |
| T-14 | 시점별 재계산, 지연 수납, 채권 발생 전이나 추가 청구 전 입금의 충당, 충당을 풀어 다른 채권에 다시 충당, 충당 귀속일보다 먼저 일어난 차지백, 충당을 푼 뒤에 온 앞선 날짜의 차지백, 마감 이후 정정, projection 대사, 금액 합/상태 | postingDate/knownAt별 기대 잔액, 마감 불변 | UAT-14, R08-01~05 |
| T-15 | original/대체 문서와 승인된 재충당, 기존 금액 0원화 실패 rollback | 한 회차 원본 하나, 이전 취소 linkage, 거래 중복 없음 | UAT-15, R03-06, R07-02 |
| T-16 | PG 1만원 승인, net 정산 9,700, 외부 누락/불일치/미매칭, 해결내역 | AR 0, fee 분리, 대사 case 및 내역 export | UAT-16, R09-01~05 |
| T-17 | 여러 기준일/연체 기간, 회수율/상각, 운영 필터 및 상세 내비게이션 | aging 합=B, 합계·상세 동일, 회수와 상각 구분 | R10-01~05, §11 |
| T-18 | 권한 없는 사용자/다른 고객 접근, self-approval, approve 이후 금액 변경, 민감 정보 노출 검증 | 403/409, 조회 제한, audit, 승인 재검토 | UAT-18, R01-08, R06-03, R07-07 |
| T-19 | 예상 청구만 존재/인식 미확정/0원/지원 안 되는 정책 | 미확정 AR 금지, 0원은 ZERO_CHARGE, 정책 게이트 | PRD §3/6/13, R02-09 |
| T-20 | TX 중 roll back, outbox publish 후 ACK 전 장애, inbox replay, 수신자 장애 | 업무/이벤트 원자 커밋, 같은 ID 재전송, 전달 상태 조회 | R06-04/05/06, §12 |

### 18.2 테스트 계층

1. 단위 테스트: Clock/Calendar/Pricing/StateMachine/금액 값 객체. 고정 예시와 property-based 생성 (월일 조합, 무작위 양수 할인·충당·차감, Monetary overflow).
2. DB 통합 테스트: 실제 PostgreSQL 또는 동등 테스트 인스턴스에서 unique/check/FK, append-only 권한, 트랜잭션 rollback. ORM mock만으로 금융 제약을 검증했다고 간주하지 않는다.
3. 동시성 테스트: 장벽을 사용한 두 개 이상의 독립 DB 연결에서 finalize/finalize, allocate/allocate, refund/allocate, credit/allocate, manual receipt/PG success, close/financial TX 경합. 커밋 상태에서 INV-01~17 검사.
4. PG contract test: fake adapter로 timeout-after-capture, 미승인 확정, 중복 결과, 다른 transaction ID, 취소/차지백, 멱등 키 만료; 실제 sandbox 연동 전후 결과 분류 계약 확인.
5. End-to-end UAT: 운영/고객 UI 또는 API로 PRD UAT-01~18 재현, 금액 산정 근거 및 audit/approval/linkage 검토. 화면 조작으로 원장과 외부 어댑터까지 일관성 확인.
6. 모델 검증: TD-13의 작은 TLA+ 상태 공간에서 safety, 조건부 liveness를 검증한 이후 실제 concurrency/property tests와 명세 변수↔명령↔테이블 매핑 유지. 모델 검사 통과는 코드 구현 검증의 필요조건 일부이며 충분조건 아님.

### 18.3 개발 순서와 DoD

| 단계 | 제공물(기술 범위) | 완료 게이트 |
| --- | --- | --- |
| Phase 0 | DEC 승인, 업무 용어/상태/불변식, schema migration, fake PG 계약 | 계약 인식·세금 테스트 정책/운영 차단 구분; TD-02 리뷰 |
| Phase 1 | catalog/terms/subscription, preview, cycle & pricing, issue | UAT-01~06, T-01~06/19 |
| Phase 2 | AR/receipt/allocations, append-only movements, 승인/조정/상각 | UAT-09/11/13~15/17/18, INV-04/05/06/12/13 |
| Phase 3 | payment/dunning/UNKNOWN, refund async 처리, external inbox/outbox | UAT-07/08/10/12, T-07/08/10/20 |
| Phase 4 | operations API/views, 기본 검증, 대사 및 기준일 조회 | R06/R09/R10 P0, 전체 P0 UAT |
| Phase 5 | P1 자동 매칭, 상세 대사, KPI/aging·회계 확장 | R09/R10 전체 검수, 성능/운영 게이트 |

각 개발 티켓/PR의 description에 `PRD IDs, TD ID, INV IDs, T IDs`를 반드시 표시한다. 금융 도메인 변경은 테스트 및 schema migration 검토, 금액 영향 검토, 실패 복구 경로까지 확인한다. 완료 체크: 요구사항의 정상/예외 흐름, DB 제약과 거래 이력, 권한, 멱등 재처리 및 관측 지표, 문서 갱신. 실제 P0 출시 전에는 DEC의 OPEN 항목, 공급자 계약, 장애 복구/데이터 보존, 수납/청구 회계정책, 운영 SLO를 승인해야 한다.

---

## 부록 A. 요구사항 추적 매트릭스 (RTM)

역추적: PRD의 모든 세부 요구사항 원문, 이 요구사항을 구현하거나 보조하는 기술설계 ID 및 기술 검증 IDs. 여러 설계가 연결된 경우 공동으로 요구사항을 충족한다. 표의 관련 설계 열은 TD-01~17의 직접 매칭 코멘트와 동일하며 TD-18의 테스트 명세는 검증 테스트 열로 추적한다. P1 상세 기능은 후속 개발 대상으로 유지한다.

| PRD ID | 기획서 원문 | 관련 설계 | 검증 테스트 |
| --- | --- | --- | --- |
| R01-01 | 운영자는 요금제 명칭, 서비스 제공 조건, 가격, 과금 주기를 등록하고 판매 상태를 관리할 수 있다. | TD-01, TD-03, TD-04, TD-14 | T-03, T-18 |
| R01-02 | 신규 요금제 등록 및 가격 변경 시 적용 시작일과 적용 대상(신규/기존 구독자)을 선택하거나 확인할 수 있다. | TD-03, TD-04 | T-03 |
| R01-03 | 고객별로 가입일, 요금제, 과금 주기, 청구 기준일, 할인 조건 및 구독 상태를 관리한다. | TD-03, TD-04, TD-05, TD-06 | T-02, T-03 |
| R01-04 | 구독 조건 변경 시 즉시 적용 또는 다음 회차부터 적용 여부를 명확히 표시한다. 예약 변경 및 취소를 지원한다. | TD-03, TD-04, TD-05, TD-06, TD-14 | T-02, T-03 |
| R01-05 | 운영자는 일시정지, 재개, 해지 등 상태 변경을 수행하고 결과를 확인할 수 있다. | TD-03, TD-05, TD-06 | T-02, T-12 |
| R01-06 | 금액 및 날짜에 영향을 주는 변경은 적용 전 예상 청구액·이용기간·적용일을 확인할 수 있어야 한다. | TD-03, TD-04, TD-06, TD-07, TD-14 | T-02, T-03, T-04 |
| R01-07 | 과거에 확정된 청구에는 이후 요금제 변경을 소급 적용하지 않는다. | TD-03, TD-04, TD-07, TD-08, TD-13 | T-03, T-06 |
| R01-08 | 변경 전후 조건, 적용일, 처리일, 처리자, 변경 사유를 확인할 수 있다. | TD-03, TD-04, TD-14 | T-02, T-18 |
| R02-01 | 이용 시작일·종료일, 청구일, 납부기한, 자동결제 예정일, 실제 납부일을 구분하여 표시한다. | TD-03, TD-06, TD-16 | T-01, T-02, T-17 |
| R02-02 | 가입 기준일, 과금 주기, 월말, 윤년, 일시정지 및 재개 조건을 반영하여 다음 청구일을 산정한다. | TD-03, TD-06 | T-01, T-02 |
| R02-03 | 결제 예정일을 변경하는 업무와 이용기간 자체를 변경하는 업무를 구분한다. | TD-06, TD-14 | T-02 |
| R02-04 | 중도 가입·해지·일시정지 및 요금제 변경의 일할 계산 여부와 계산 기준을 일관되게 적용한다. | TD-03, TD-06, TD-07 | T-04 |
| R02-05 | 요금제 변경에 따른 추가 청구, 차감 또는 다음 회차 반영액을 명확히 구분한다. | TD-03, TD-07, TD-08, TD-09 | T-04, T-11 |
| R02-06 | 정액 할인, 정률 할인, 할인 기간, 할인 적용 순서와 중복 할인 가능 여부를 관리한다. | TD-03, TD-04, TD-07 | T-05 |
| R02-07 | 원 단위 반올림, 할인액 상한, 세금 적용 기준 등 금액 계산 원칙을 명시한다. | TD-02, TD-03, TD-07 | T-04, T-05, T-19 |
| R02-08 | 고객과 운영자는 회차별 예정액·확정액 및 가격, 할인, 일할 계산, 조정 내역 등 산정 근거를 확인한다. | TD-03, TD-07, TD-08, TD-14, TD-16 | T-03, T-04, T-05, T-17 |
| R02-09 | 청구 전 변경으로 예상 금액이 바뀌는 것은 허용하되, 확정 후 변경은 조정 거래로 관리한다. | TD-03, TD-04, TD-07, TD-08, TD-09 | T-03, T-04, T-19 |
| R03-01 | 동일한 구독의 청구 회차를 유일하게 식별한다. 날짜 변경만으로 별도 회차가 생성되지는 않는다. | TD-03, TD-06, TD-08, TD-13 | T-01, T-06 |
| R03-02 | 동일 회차의 원본 청구는 중복 확정하지 않는다. 적법한 추가 청구·차감·재발행은 기존 청구와 구분한다. | TD-03, TD-08, TD-13 | T-06, T-15 |
| R03-03 | 기존 회차의 결제 재시도와 다음 회차의 신규 청구를 구분한다. 재시도로 새 채권을 발생시키지 않는다. | TD-03, TD-11, TD-12, TD-13 | T-07, T-08 |
| R03-04 | 결제 결과 미확인 상태에서는 실제 승인 여부를 확인한 뒤 후속 결제를 결정한다. | TD-03, TD-11, TD-12, TD-13 | T-07 |
| R03-05 | 동일 결제 또는 동일 수납 결과가 반복 전달되어도 한 번만 반영한다. | TD-03, TD-08, TD-10, TD-11, TD-13, TD-15 | T-06, T-07, T-20 |
| R03-06 | 취소 및 재발행이 필요한 경우 원본, 취소 사유, 대체 청구 간 관계를 확인할 수 있다. | TD-03, TD-08, TD-09, TD-13 | T-06, T-15 |
| R03-07 | 자동결제와 수기 수납이 경합하여 실제 과납이 발생하면 초과 수납금을 별도 보존하고 정리하도록 안내한다. | TD-03, TD-10, TD-11, TD-13 | T-10 |
| R04-01 | 결제 실패, 승인 여부 미확인, 일시적 오류, 카드 만료, 한도 초과 등 원인에 따라 후속 업무를 구분한다. | TD-03, TD-11, TD-12 | T-07, T-08 |
| R04-02 | 재시도 횟수·간격·중단 사유와 결제수단 변경 필요 여부를 회수 정책으로 관리한다. | TD-02, TD-03, TD-04, TD-12 | T-08 |
| R04-03 | 재시도 대상, 예정일, 시도별 결과, 남은 금액을 운영자가 확인할 수 있다. | TD-03, TD-11, TD-12, TD-14, TD-16 | T-08, T-17 |
| R04-04 | 고객에게 실패 사실과 납부 또는 결제수단 변경 방법을 안내한다. | TD-03, TD-12, TD-14, TD-15 | T-08, T-20 |
| R04-05 | 미회수 금액과 납부기한에 따라 연체 여부를 판단한다. 결제 실패 자체를 연체로 보지 않는다. | TD-06, TD-09, TD-12, TD-16 | T-08, T-17 |
| R04-06 | 재시도 종료 후 이용정지 또는 해지 여부를 정책에 따라 처리하고 이미 확정된 채권은 별도로 관리한다. | TD-03, TD-05, TD-09, TD-12 | T-12 |
| R04-07 | 완납, 청구 취소, 재시도 정책 중단 등 사유가 발생하면 불필요한 추가 결제 요청을 중단한다. | TD-03, TD-11, TD-12, TD-13 | T-08, T-10 |
| R05-01 | 자동결제, 계좌입금, 기타 인정되는 납부 내역을 수납 거래로 관리한다. | TD-03, TD-10, TD-11 | T-09 |
| R05-02 | 입금일, 입금자, 거래 식별 정보, 실수납액, 수납수단 및 증빙을 확인한다. | TD-03, TD-10, TD-14, TD-16 | T-09, T-16, T-18 |
| R05-03 | 수납 담당자는 확인된 입금을 특정 청구 또는 채권에 수기로 충당하고 처리자·사유를 기록한다. | TD-03, TD-10, TD-14 | T-09 |
| R05-04 | 한 채권에 여러 수납 거래를 충당하는 부분 수납을 지원한다. | TD-03, TD-10, TD-13 | T-09 |
| R05-05 | 한 입금으로 여러 채권을 회수할 경우 충당 금액과 충당 순서를 확인한다. | TD-03, TD-10, TD-14 | T-09 |
| R05-06 | 고객 일치 여부가 불명확한 입금 또는 과납액은 미충당 수납금으로 관리한다. | TD-03, TD-10, TD-11, TD-16 | T-09, T-10, T-16 |
| R05-07 | 잘못 충당한 수납 내역은 사유를 기록하여 취소 또는 재충당할 수 있다. | TD-03, TD-09, TD-10, TD-13 | T-13 |
| R05-08 | 유효 수납액과 채권 잔액에 근거하여 미납·부분 수납·완납 여부를 판단한다. 운영자가 상태값만 임의 변경하여 완납 처리할 수 없다. | TD-09, TD-10, TD-14 | T-09, T-13, T-18 |
| R06-01 | 구독, 청구, 채권, 결제, 수납, 수납금 충당의 상태를 각각 확인할 수 있다. | TD-01, TD-03, TD-05, TD-08, TD-09, TD-10, TD-11, TD-16 | T-09, T-12, T-17 |
| R06-02 | 고객별 구독 상태와 모든 회차의 청구 예정액·확정액·회수액·미수잔액을 함께 조회한다. | TD-06, TD-09, TD-14, TD-16 | T-12, T-17 |
| R06-03 | 주요 조건 및 거래 변경 시 변경 전후 값, 적용 시점, 처리자, 사유 및 승인 이력을 보존한다. | TD-03, TD-04, TD-09, TD-14 | T-13, T-18 |
| R06-04 | 구독 변경, 청구 확정, 결제 결과, 수납, 채권 조정, 완납, 연체 등 업무 결과를 필요한 외부 시스템으로 전달한다. | TD-01, TD-03, TD-13, TD-15 | T-20 |
| R06-05 | 외부 업무 전달이 실패하거나 확인되지 않으면 담당자가 진행 상태와 사유를 확인하고 후속 조치를 수행한다. | TD-03, TD-15, TD-17 | T-20 |
| R06-06 | 고객에게 전달된 청구·납부 안내 내용과 처리 시점을 확인할 수 있다. | TD-03, TD-12, TD-15, TD-16 | T-08, T-20 |
| R07-01 | 확정 청구 금액은 직접 덮어쓰지 않고 추가 청구 또는 차감 내역으로 정정한다. | TD-03, TD-08, TD-09, TD-13 | T-11, T-15 |
| R07-02 | 청구 취소 시 원본 청구, 취소 대상 금액, 사유 및 잔여 채권을 확인할 수 있다. | TD-08, TD-09 | T-11, T-15 |
| R07-03 | 이미 수납한 금액이 있는 경우 청구 차감과 환불 또는 미충당 수납금 전환을 별도로 처리한다. | TD-03, TD-09, TD-10 | T-11 |
| R07-04 | 결제 취소·환불·차지백 발생 시 기존 수납과 충당에 미치는 영향을 기록한다. 계약상 지급 의무가 남는 경우 채권 회수 상태를 갱신한다. | TD-03, TD-09, TD-10, TD-11 | T-11 |
| R07-05 | 회수 불가능 채권은 승인된 사유에 따라 상각한다. 원래 채권과 회수·상각 내역은 보존한다. | TD-09, TD-14 | T-13, T-18 |
| R07-06 | 잘못된 조정 및 상각의 정정, 상각 후 회수는 기존 거래와 연결하여 처리한다. | TD-03, TD-09, TD-10, TD-13 | T-13 |
| R07-07 | 승인 대상 금액 조정·수납 취소·환불·상각은 승인 전후 내역을 구분한다. | TD-03, TD-13, TD-14 | T-11, T-18 |
| R08-01 | 채권별 최초 발생액, 추가 청구액, 차감액, 유효 충당액, 상각액, 미수잔액을 표시한다. | TD-03, TD-09, TD-13, TD-16 | T-09, T-14 |
| R08-02 | 각 금액 변동 시점, 거래 유형, 원본 거래 관계, 변동 후 잔액을 조회한다. | TD-03, TD-09, TD-13 | T-13, T-14 |
| R08-03 | 특정 기준일의 채권 잔액 및 거래 내역을 확인한다. | TD-03, TD-09, TD-16, TD-17 | T-14, T-17 |
| R08-04 | 마감 이후의 정정은 원본 이력을 보존하고 적절한 귀속일과 조정 사유를 확인할 수 있어야 한다. | TD-03, TD-09, TD-13, TD-17 | T-14 |
| R08-05 | 수납 충당액은 확인된 유효 수납금과 회수 가능한 미수잔액을 초과하지 않아야 한다. 초과 금액은 미충당 수납금으로 관리한다. | TD-03, TD-09, TD-10, TD-13 | T-09, T-10, T-11, T-14 |
| R09-01 | 결제 내역, 은행 입금 내역, 결제 취소·환불 등 외부 자료와 내부 거래를 비교한다. | TD-03, TD-10, TD-11, TD-16 | T-16 |
| R09-02 | 누락, 중복, 금액 불일치, 시점 차이, 고객 미매칭 등 차이 유형을 확인한다. | TD-03, TD-15, TD-16 | T-16 |
| R09-03 | 대사 차이별 담당자, 원인, 확인 상태, 조치 내역을 관리한다. | TD-03, TD-14, TD-16 | T-16, T-18 |
| R09-04 | 카드 승인과 결제사 정산금 입금을 구분한다. 정산 시점·수수료 차이를 고객의 미수금과 혼동하지 않는다. | TD-03, TD-11, TD-16 | T-16 |
| R09-05 | 채권 현황과 외부 회계 자료를 기준일별로 비교하고 필요한 내역을 조회·내보낼 수 있다. | TD-09, TD-16 | T-14, T-16 |
| R10-01 | 구독 상태, 회차, 채권 상태, 기간, 결제수단, 담당자 등의 조건으로 조회한다. | TD-14, TD-16 | T-17 |
| R10-02 | 발생 채권, 회수액, 미수잔액, 연체액, 상각액, 미충당 수납금을 구분하여 제공한다. | TD-09, TD-10, TD-16 | T-14, T-17 |
| R10-03 | 납부기한 기준으로 미도래·1~30일·31~60일·61~90일·90일 초과 등의 연체 기간별 잔액을 제공한다. | TD-06, TD-09, TD-16 | T-17 |
| R10-04 | 발생 기간별 회수율과 결제 재시도 성과를 확인한다. | TD-12, TD-16 | T-17 |
| R10-05 | 요약 지표에서 해당 고객 및 회차의 거래 상세로 이동하고 조회 결과를 업무용 자료로 내보낼 수 있다. | TD-14, TD-16 | T-17 |

## 부록 B. 추적성 검증 결과 (rev.1)

이번 보완은 기존 설계 로직을 변경하는 것이 아니라 누락된 요구사항 원문 코멘트와 설계/추적표의 연결 정합성을 회복하는 변경이다.

| 검사 항목 | 이전 | 보완 후 |
| --- | ---: | ---: |
| 상세 요구사항의 직접 코멘트 연결 | 50 / 67 | 67 / 67 |
| 코멘트로 연결되지 않은 상세 요구사항 | 17 | 0 |
| 코멘트에 있고 RTM에 없는 연결 | 6 | 0 |
| 데이터 모델 표에만 있고 RTM에 없는 연결 | 45 | 0 |
| RTM의 요구사항-구현 설계 쌍 | 189 | 240 |
| 직접 코멘트와 RTM 불일치 연결 | 있음 | 0 |
| 원문 불일치 및 존재하지 않는 요구사항/설계/테스트 ID | — | 0 |

### 추가된 직접 코멘트 대상 17개

`R01-03`, `R01-04`, `R01-08`, `R04-03`, `R04-04`, `R04-05`, `R05-01`, `R05-02`, `R05-07`, `R06-03`, `R06-06`, `R07-02`, `R07-04`, `R09-02`, `R09-03`, `R09-05`, `R10-01`

### 사용자 검토에서 확인한 역추적 누락 6개

- R03-04 → TD-13: 미확인·송신 중인 결제 시도의 동시 활성화를 제한하는 부분 유일 인덱스 및 상태 가드를 둔다.
- R03-05 → TD-08: FinalizeCycle의 operationKey와 원본 확정 검사를 통해 업무 재실행의 중복 원본 발생을 차단한다. 외부 결제·수납의 중복 반영은 TD-10/11/13/15와 함께 보장한다.
- R06-01 → TD-01: 도메인별 쓰기 소유권 및 조회 책임을 분리하여 상태 간 혼동을 방지한다.
- R08-01 → TD-13: P, A, W, B의 금액 투영 CHECK 및 원장 합 대사로 각 잔액의 정합성을 강제한다.
- R08-03 → TD-17: 기준일·Clock을 명시한 검증과 복구 시 금융 내역 대사 규칙으로 과거 잔액의 재현성을 보조한다.
- R08-04 → TD-17: 정정 근거의 로그·감사 및 복원 시 대사 규칙으로 마감 이후 원본 보존과 추적성을 보조한다.

### 추가로 확인한 TD-03 데이터 모델 연결 45개

TD-03 데이터 모델 표의 PRD 매칭 열에는 이미 표시되어 있었으나 기존 RTM에는 빠져 있었으므로 정식 코멘트와 RTM에 추가했다. 이는 데이터 모델의 보조 역할을 나타내며 TD-03만으로 해당 기능을 충족한다는 의미가 아니다.

`R01-04`, `R01-05`, `R01-06`, `R01-07`, `R01-08`, `R02-02`, `R02-04`, `R02-05`, `R02-06`, `R02-08`, `R02-09`, `R03-02`, `R03-03`, `R03-04`, `R03-05`, `R03-06`, `R03-07`, `R04-01`, `R04-02`, `R04-03`, `R04-04`, `R04-06`, `R04-07`, `R05-03`, `R05-04`, `R05-05`, `R05-06`, `R05-07`, `R06-01`, `R06-03`, `R06-04`, `R06-05`, `R06-06`, `R07-01`, `R07-03`, `R07-04`, `R07-06`, `R07-07`, `R08-03`, `R08-04`, `R08-05`, `R09-01`, `R09-02`, `R09-03`, `R09-04`

### 재검증 규칙

- PRD 원문의 상세 요구사항 ID 집합과 RTM의 ID 집합이 정확히 일치한다.
- 각 구현 설계 절의 직접 코멘트에서 (PRD ID, TD ID) 쌍을 추출하고 RTM의 관련 설계 열을 전개한 쌍과 양방향으로 비교한다. 두 차집합은 모두 비어 있어야 한다.
- 코드 주석과 TD-03의 매칭 열에서 추출한 추가 쌍도 직접 코멘트 및 RTM에 포함한다.
- 각 직접 코멘트 및 RTM의 인용 원문을 PRD의 해당 요구사항 텍스트와 정확히 비교한다.
- 모든 RTM의 T-xx가 TD-18에 존재하는지 확인한다. TD-18의 테스트 매핑은 직접 구현 설계 쌍이 아닌 검증 관계로 관리한다.

문서 추적성 검사 기준을 충족했으며, 실제 코드 구현이나 테스트 실행, 또는 기능별 요구사항 충족 증명은 아직 수행되지 않았다.
