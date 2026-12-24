# 구독 청구 및 채권 관리

구독 계약에서 회차별 청구를 확정하고, 받을 돈(채권)과 받은 돈(수납)을 추가만 가능한 원장으로 관리하는 백엔드다. 자동결제와 재시도, 계좌입금 충당, 감액·상각·환불, 외부 거래 비교를 API로 제공한다. 화면은 없다.

Java 21, Spring Boot, PostgreSQL을 쓰는 모듈러 모놀리스다. 돈이 중복되거나 사라지지 않아야 하는 규칙은 TLA+로 먼저 검사하고, 코드와 테스트를 명세의 이름에 대응시켰다.

> 실제 결제사는 아직 연결하지 않았다. 지금은 가짜 결제사로만 실행한다. [아직 없는 것](#아직-없는-것)을 먼저 본다.

## 동작 방식

```mermaid
flowchart LR
    S[구독 계약] --> C[청구 회차] --> I[청구서 확정<br>채권 발생]
    I --> P[자동결제·재시도]
    I --> D[계좌입금 등록]
    P --> R[수납]
    D --> R
    R --> A[충당]
    A --> X[감액·환불·상각]
```

- **금액은 덮어쓰지 않는다.** 채권과 수납의 변동을 기록으로 추가하고, 잔액은 그 합이다. 틀린 금액은 조정 거래로 바로잡는다.
  - 미수잔액 = 순확정액 − 충당 − 상각
  - 수납금 = 반환 + 충당 + 미충당
- **한 고객의 금액 처리는 한 줄로 세운다.** 고객별 DB 락을 잡고 한 트랜잭션에서 끝낸다. 다른 고객끼리는 동시에 처리한다.
- **결제 결과를 모르면 실패로 보지 않는다.** 결제사에서 확인할 때까지 `UNKNOWN`으로 두고 새 결제를 막는다.
- **과거 잔액을 다시 볼 수 있다.** 기준일(`asOfDate`)의 잔액과, 어느 시점에 알고 있던(`knownAt`) 잔액을 조회한다.
- **감액, 추가 청구, 상각, 환불, 청구 취소는 승인을 거친다.** 요청한 사람은 자기 요청을 승인할 수 없다.

## 실행

Docker와 Java 21이 필요하다. 기본 Java가 21이 아니어도 21이 설치돼 있으면 Gradle이 찾아 쓴다.

```bash
docker compose up -d --wait
```

```bash
RECOVERY_EPOCH=0 PAYMENT_PROVIDER=fake ./gradlew bootRun
```

`http://localhost:8080/actuator/health`가 `UP`이면 떴다. 다른 API는 모두 로그인이 필요하다(결제사 웹훅은 서명으로 확인한다). 이 서비스는 토큰을 발급하지 않으므로, 서명을 확인할 공개 키(JWKS)의 주소를 `JWK_SET_URI`로 준다. 토큰에는 다음 값이 있어야 한다.

| 클레임 | 값 |
|---|---|
| `sub` | 처리자. 변경 이력에 남는다 |
| `roles` | `CUSTOMER`, `CATALOG_OPERATOR`, `SUBSCRIPTION_OPERATOR`, `COLLECTION_OPERATOR`, `FINANCE_OPERATOR`, `APPROVER`, `SUPPORT_READONLY` 가운데 하나 이상 |
| `customer_id` | 고객이면 고객 번호(UUID) |

토큰을 발급하는 개발용 도구는 없다. 토큰 없이 전체 흐름을 보려면 [검수 시나리오](#테스트)를 돌린다.

### 설정

| 환경 변수 | 뜻 | 기본값 |
|---|---|---|
| `RECOVERY_EPOCH` | 복구 번호. 백업에서 복원할 때마다 1씩 올린다 | 없음. 꼭 적는다 |
| `PAYMENT_PROVIDER` | `fake`면 가짜 결제사. 결제 기록이 메모리에만 있으므로 운영에 쓰지 않는다 | 없음. 결제사가 없으면 시작하지 않는다 |
| `JWK_SET_URI` | 토큰의 공개 키 주소 | `http://localhost:9000/oauth2/jwks` |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | 애플리케이션 DB 계정. 확정 기록을 고치거나 지울 권한이 없다 | `compose.yaml`의 값 |
| `DB_OWNER_USER`, `DB_OWNER_PASSWORD` | 스키마 소유자. Flyway만 쓴다 | `compose.yaml`의 값 |

### 주기 작업

앱 안에서 돈다.

| 작업 | 간격 |
|---|---|
| 받은 웹훅 처리, 고객 안내와 외부 시스템 전달 | 5초 |
| 환불 요청 보내기 | 10초 |
| 예정된 자동결제, 결과를 모르는 환불 확인 | 1분 |
| 회차 청구 확정, 결과를 모르는 결제 확인 | 5분 |
| 끝난 회수 정리, 미납 구독의 이용정지, 연체 안내 | 1시간 |

### 백업에서 복원할 때

1. 앱을 모두 끄고 DB를 복원한다.
2. **`RECOVERY_EPOCH`를 1 올려** 다시 띄운다. DB에 저장된 번호와 다르므로 결제와 환불 요청이 나가지 않는다.
3. 결제사와 은행의 거래를 `POST /admin/external-transactions`로 등록해 비교한다. 사라진 카드 결제는 `POST /admin/dunning-cases/{채권}/lost-payments`로 수납에 다시 등록한다.
4. `POST /admin/external-requests/finish-recovery-check`로 대조가 끝났음을 기록하고 `POST /admin/external-requests/turn-on`으로 다시 켠다.

번호를 올리지 않으면 이미 결제한 청구를 다시 결제할 수 있다.

## API

주요 경로다. 요청과 응답의 형식은 각 모듈의 `*Controller`에 있다.

| 하는 일 | 경로 | 값을 바꾸는 역할 |
|---|---|---|
| 요금제와 정책 등록, 발행, 판매 | `/admin/plans`, `/admin/plan-versions`, `/admin/policy-versions` | `CATALOG_OPERATOR` |
| 구독 시작, 정지와 해제 | `/subscriptions`, `/admin/subscriptions/{id}/suspend`·`restore` | `SUBSCRIPTION_OPERATOR` |
| 변경 미리보기와 예약, 즉시 업그레이드 | `/subscriptions/{id}/changes`, `/subscriptions/{id}/upgrades` | `CUSTOMER`, `SUBSCRIPTION_OPERATOR` |
| 결제수단 등록, 직접 결제 | `/payment-methods`, `/receivables/{id}/payments` | `CUSTOMER` |
| 회차와 청구서, 내 청구 요약 조회 | `/subscriptions/{id}/cycles`, `/invoices/{id}`, `/me/billing-summary` | |
| 입금 등록, 충당과 취소, 이의 제기 | `/admin/deposits`, `/admin/receipts`, `/admin/allocations`, `/admin/receivables/{id}/dispute` | `COLLECTION_OPERATOR` |
| 자동결제 현황과 중지 | `/admin/dunning-cases` | `COLLECTION_OPERATOR` |
| 감액, 추가 청구, 상각, 환불, 청구 취소 요청 | `/admin/receivables/{id}/adjustments`·`charges`·`writeoffs`, `/admin/receipts/{id}/refunds`, `/admin/invoices/{id}/void` | `FINANCE_OPERATOR` |
| 승인과 반려 | `/admin/approvals` | `APPROVER` |
| 외부 거래 비교, 마감, 외부 요청 중지와 재개 | `/admin/external-transactions`, `/admin/reconciliation-cases`, `/admin/close-periods`, `/admin/external-requests` | `FINANCE_OPERATOR` |
| 채권 목록, 잔액, 원장, 집계 조회 | `/admin/receivables`, `/admin/receivables/{id}/balance`·`movements`, `/admin/reports/summary` | |
| 결제사 웹훅 | `/webhooks/pg/{provider}` | 서명으로 확인 |

- 업무 데이터를 바꾸는 요청에는 `Idempotency-Key` 헤더가 있어야 한다. 같은 번호와 내용으로 다시 보내면 처음 결과를 돌려주고, 내용이 다르면 거부한다. 미리보기와 웹훅에는 필요 없다.
- 업무 오류의 응답에는 `code`와 사유(`detail`)가 있다. `code`의 종류는 [ErrorCode.java](src/main/java/com/example/subscription/common/ErrorCode.java)에 있다.

## 코드 구성

`src/main/java/com/example/subscription/` 아래 모듈이다. 다른 모듈은 `application/port`와 `common`으로만 부르고, 이 규칙은 테스트가 확인한다.

| 모듈 | 맡는 일 |
|---|---|
| `catalog`, `subscription` | 요금제와 정책, 구독 계약과 변경 |
| `billing` | 회차, 금액 계산, 청구서 |
| `receivables` | 채권 원장, 마감 |
| `collections` | 수납 원장, 충당과 반환 기록 |
| `payment` | 결제 시도, 재시도, 결제수단 |
| `finance` | 여러 모듈에 걸친 금액 거래, 승인, 환불 |
| `integration` | 외부 전달(Outbox), 웹훅 수신(Inbox), 고객 안내 |
| `reconciliation`, `reporting` | 외부 거래 비교, 조회와 집계 |

그 밖에 `spec/`에 TLA+ 명세와 모델, `src/main/resources/db/migration/`에 DB 스키마가 있다.

## 테스트

전체 테스트다. Docker가 실행 중이어야 하고, PostgreSQL 컨테이너는 테스트가 직접 띄운다.

```bash
./gradlew test
```

검수 시나리오 UAT-01~18만 돌린다. 띄운 앱에 HTTP로 요청해 확인한다.

```bash
./gradlew test --tests '*AcceptanceTest'
```

모든 TLA+ 모델을 기대 결과와 비교한다. 처음 돌릴 때 TLC를 내려받는다.

```bash
spec/tlc.sh
```

명세, `@Tla…` 애너테이션, 규칙 이름의 테스트를 바꾸면 대응 문서를 다시 만든다.

```bash
UPDATE_SPEC_MAPPING=1 ./gradlew test --tests '*SpecMappingTest'
```

## 문서

| 문서 | 내용 |
|---|---|
| [요구사항](docs/requirements.md) | 규칙과 정한 정책. 다른 문서와 다르면 이것을 따른다 |
| [구조](docs/architecture.md) | 모듈, 트랜잭션, 외부 연결의 결정 |
| [명세와 코드의 대응](docs/spec-mapping.md) | 명세의 액션과 불변식마다 코드와 테스트. 테스트가 만들고 확인한다 |
| [구현 계획](docs/plan.md) | 단계와 작업 |
| [기획서](docs/subscription-receivables-prd-v0.2.md), [기술설계서](docs/subscription-receivables-tdd-v0.3.md) | 원문. [연결 지도](docs/prd-tdd-map.html)는 브라우저로 연다 |

## 아직 없는 것

- **실제 외부 연결:** 결제사(`PaymentProvider`), 웹훅 서명 확인(`WebhookVerifier`), 고객 안내 발송(`NotificationSender`), 외부 시스템 전달(`ExternalSystem`)은 인터페이스만 있다. 구현하기 전에는 웹훅을 거부하고, 안내와 전달은 보내지 않고 대기로 남긴다.
- **다음 출시로 미룬 규칙:** R09-05, R10-03, R10-04, R10-05와 R10-01의 담당자 조건(Q28, Q52).
