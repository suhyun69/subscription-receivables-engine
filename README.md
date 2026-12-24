# 구독 청구 및 채권 관리

구독 계약에서 회차별 청구를 확정하고, 받을 돈(채권)과 받은 돈(수납)을 추가만 가능한 원장으로 관리하는 백엔드다. 자동결제와 재시도, 계좌입금 충당, 감액·상각·환불, 외부 거래 비교를 API로 제공한다. 화면은 없다.

Java 21, Spring Boot, PostgreSQL을 쓰는 모듈러 모놀리스다. 돈이 중복되거나 사라지지 않아야 하는 규칙은 TLA+로 먼저 검사하고, 코드와 테스트를 명세의 이름에 대응시켰다.

## 실행

Docker와 JDK가 필요하다. Java 21이 아니면 Gradle이 설치된 Java 21을 찾아 쓴다.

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

값을 바꾸는 요청에는 `Idempotency-Key` 헤더가 있어야 한다. 같은 번호로 다시 보내면 처음 결과를 돌려준다.

### 설정

| 환경 변수 | 뜻 | 기본값 |
|---|---|---|
| `RECOVERY_EPOCH` | 복구 번호. 백업에서 복원할 때마다 1씩 올린다 | 없음. 꼭 적는다 |
| `PAYMENT_PROVIDER` | `fake`면 가짜 결제사. 결제 기록이 메모리에만 있으므로 운영에 쓰지 않는다 | 없음. 결제사가 없으면 시작하지 않는다 |
| `JWK_SET_URI` | 토큰의 공개 키 주소 | `http://localhost:9000/oauth2/jwks` |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | 애플리케이션 DB 계정. 확정 기록을 고치거나 지울 권한이 없다 | `compose.yaml`의 값 |
| `DB_OWNER_USER`, `DB_OWNER_PASSWORD` | 스키마 소유자. Flyway만 쓴다 | `compose.yaml`의 값 |

청구 확정, 자동결제, 환불, 외부 전달은 앱 안의 주기 작업으로 돈다. 여러 대를 띄워도 된다.

### 백업에서 복원할 때

1. 앱을 모두 끄고 DB를 복원한다.
2. **`RECOVERY_EPOCH`를 1 올려** 다시 띄운다. DB에 저장된 번호와 다르므로 결제와 환불 요청이 나가지 않는다.
3. 결제사와 은행의 거래를 `POST /admin/external-transactions`로 등록해 비교한다. 사라진 카드 결제는 `POST /admin/dunning-cases/{채권}/lost-payments`로 수납에 다시 등록한다.
4. `POST /admin/external-requests/finish-recovery-check`로 대조가 끝났음을 기록하고 `turn-on`으로 다시 켠다.

번호를 올리지 않으면 이미 결제한 청구를 다시 결제할 수 있다.

## 테스트

```bash
./gradlew test
```

```bash
spec/tlc.sh
```

앞은 전체 테스트이고 Docker의 PostgreSQL을 쓴다. 뒤는 모든 TLA+ 모델을 기대 결과와 비교한다. 검수 시나리오 UAT-01~18은 `src/test/java/com/example/subscription/e2e/`에서 띄운 앱에 HTTP로 요청해 확인한다.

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
