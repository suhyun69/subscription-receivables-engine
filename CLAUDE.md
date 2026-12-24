# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 현재 상태

구독 청구 및 채권 관리 서비스. `docs/plan.md`의 모든 단계를 구현했다. 실행 방법과 설정, 복원 절차, 아직 없는 외부 연결은 `README.md`에 있다. 실제 결제사는 없고 가짜 결제사(`PAYMENT_PROVIDER=fake`)로만 실행한다.

## 명령

```bash
# 전체 테스트. PostgreSQL 컨테이너를 쓰므로 Docker가 실행 중이어야 한다
./gradlew test
./gradlew test --tests '*SchemaConstraintTest'
./gradlew test --tests 'com.example.subscription.finance.*'

# 띄운 앱에 HTTP로 요청하는 검수 시나리오(UAT-01~18)
./gradlew test --tests '*AcceptanceTest'

# 로컬 DB와 앱
docker compose up -d --wait
RECOVERY_EPOCH=0 PAYMENT_PROVIDER=fake ./gradlew bootRun

# 액션, 불변식, 규칙과 코드의 대응을 확인하고 docs/spec-mapping.md를 다시 만든다
UPDATE_SPEC_MAPPING=1 ./gradlew test --tests '*SpecMappingTest'

# docs에서 버전이 가장 높은 PRD와 TDD로 docs/prd-tdd-map.html을 다시 만든다
node tools/prd-tdd-map/build.js

# 버전을 직접 지정한다
node tools/prd-tdd-map/build.js <prd.md> <tdd.md>

# 모든 TLA+ 모델을 기대 결과와 비교한다 (약 30초). 요구사항 하나, 모델 하나만 돌릴 수도 있다
spec/tlc.sh
spec/tlc.sh R07
spec/tlc.sh -v R07_bad_noreserve   # 반례까지 출력
```

## 문서

- `docs/subscription-receivables-prd-v*.md`: 기획서. 상세 요구사항 ID는 `R01-01` 형식, 검수 시나리오는 `UAT-01` 형식이다.
- `docs/subscription-receivables-tdd-v*.md`: 기술설계서. 설계 `TD-xx`, 불변식 `INV-xx`(TD-13), 테스트 `T-xx`(TD-18), 정책 결정 `DEC-xx`(TD-02). `DEC`의 `OPEN`·`PROPOSED` 표시는 TDD 작성 당시의 것이다. 정책은 `docs/requirements.md`의 "정한 것"을 따른다.
- TDD의 `[PRD:Rxx-xx]` 코멘트와 부록 A 추적표(RTM)의 "관련 설계" 열은 양방향으로 일치해야 한다. 한쪽을 고치면 다른 쪽도 고친다.
- `docs/prd-tdd-map.html`은 생성물이다. 화면은 `tools/prd-tdd-map/template.html`을 고치고 다시 빌드한다. 연결선은 TDD의 코멘트, `TD-xx.` 절 제목, 표의 `PRD` 열, `docs/requirements.md`의 규칙 표·`(사용자 결정, Qxx)`·"설계와 연결" 표, `docs/architecture.md`의 "정한 것" 표를 읽어 그리므로 표기를 바꾸면 선이 빠진다.
- `docs/spec-mapping.md`는 생성물이다. 명세, 애너테이션, 규칙 이름의 테스트를 바꾸면 다시 만든다. 다르면 `SpecMappingTest`가 실패한다.
- `docs/templates/`: 단계별 산출물(`docs/requirements.md`, `docs/architecture.md`, `docs/plan.md`)의 형식.

## 설계의 큰 그림

결정은 `docs/requirements.md`와 `docs/architecture.md`에 있고, TDD와 다르면 이 두 문서를 따른다. Java 21, Spring Boot, PostgreSQL, 모듈러 모놀리스. 캐시와 메시지 브로커는 쓰지 않는다.

- 흐름: 구독 계약 → 청구 회차 → 청구서 확정과 채권 발생 → 결제·수납 → 충당 → 조정·환불·상각.
- 채권 금액의 원천은 추가만 가능한 `receivable_movements`다. `receivables`의 금액은 같은 트랜잭션에서 갱신하는 조회용 투영이다. 확정 금액은 덮어쓰지 않고 조정 거래로 정정한다.
- 채권 잔액 `B = P - A - W`(순확정액 - 충당 - 상각), 수납금 `G = R + A_r + U`(반환 + 충당 + 미충당).
- 모듈은 다른 모듈의 테이블을 직접 고치지 않는다. 여러 모듈에 걸친 금액 거래는 finance 서비스가 한 DB 트랜잭션으로 조율하고, 고객별 락으로 직렬화한다.
- 외부 결제 호출은 DB 트랜잭션 밖에서 한다. 결과를 모르면 실패가 아니라 `UNKNOWN`이고, 확인될 때까지 새 결제 시도를 막는다.
- 외부 전달은 Outbox, 수신은 Inbox를 쓰며 중복 수신을 전제로 한다.

## 작업 흐름

요구사항 → 명세(.tla) → 모델(.cfg) → TLC 통과 → 계획 → 코드 순서다. 단계별 지시와 끝나는 조건은 `docs/prompts/`에 있다. 앞 단계의 조건을 채우고 사용자에게 확인받기 전에는 다음 단계로 가지 않는다.

| 단계 | 지시 | 산출물 |
|---|---|---|
| 1 | `docs/prompts/1-requirements.md` | `docs/requirements.md`, `docs/architecture.md` |
| 2 | `docs/prompts/2-spec.md` | `spec/RNN_이름.tla`(`NN`은 두 자리 번호, R01~R10), 안전/잘못된 설계별 `.cfg`, `spec/tlc.sh` |
| 3 | `docs/prompts/3-plan.md` | `docs/plan.md` |
| 4 | `docs/prompts/4-implement.md` | 코드, `docs/spec-mapping.md`, 이름 대응 테스트 |

- 1~3단계에서는 코드를 쓰지 않는다.
- 정하지 않은 것을 추측하지 않는다. `docs/requirements.md`의 "정하지 않은 것"에 선택지와 추천을 적어 묻고, 답을 받으면 "정한 것"으로 옮긴다. "정한 것"에는 원문에 근거가 있거나 사용자가 답한 것만 적는다.

## 명세

- 요구사항의 규칙은 참/거짓으로 판정되는 한 문장이다. 규칙마다 불변식이나 시간 속성을 하나 이상 둔다. 예외: `docs/requirements.md`에서 확인 방법이 "테스트"인 규칙(화면·조회·산식)은 명세에서 빼고 이름이 대응하는 테스트로 확인한다.
- 안전한 설계 모델은 통과하고, 잘못된 설계 모델은 의도한 규칙에서 반례가 나와야 한다.
- 규칙 `R07-08`은 이름이 `R07_08_`로 시작하는 불변식이나 속성이다. `RNN_safe*.cfg`는 통과, `RNN_bad_*.cfg`는 적어 둔 규칙에서 반례, `RNN_reach*.cfg`는 중요한 상황이 실제로 생기는지를 확인한다. R10은 규칙이 모두 "테스트"라 명세가 없다.
- 명세를 바꾸면 `spec/tlc.sh`로 관련 모델을 다시 검사한다.

## 코드

- 명세의 액션 하나를 메서드나 DB 트랜잭션 하나에 대응시키고 `@TlaAction`을 붙인다. 변수와 상수에는 `@TlaVariable`, `@TlaConstant`를 붙인다.
- 불변식마다 동작을 확인하는 테스트를 쓰고 `@TlaInvariant`를 붙인다.
- 테스트에서는 주기 작업이 돌지 않는다. 필요한 작업을 직접 부른다.
- 코드가 명세와 다르게 동작해야 하면 코드를 쓰지 말고 보고한다. 명세를 먼저 고친다.

## 병렬 작업

- `docs/plan.md`에서 맡은 파일만 고친다. 다른 파일이 필요하면 멈추고 보고한다.
- 명세와 공통 계약은 고치지 않는다. 틀렸다고 보이면 보고한다.
- `README.md`, `docs/spec-mapping.md`, 이름 대응 테스트는 통합 작업만 고친다.
- end-to-end 검증은 포트가 겹치므로 통합 작업에서 한 번에 하나만 돌린다.
- 테스트가 통과하면 자기 브랜치에 커밋한다.
