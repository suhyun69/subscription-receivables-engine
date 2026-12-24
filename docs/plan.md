# 구현 계획

[요구사항](requirements.md)과 [구조](architecture.md), `spec/`의 명세를 구현한다. 0단계의 순차 작업 2개, 병렬 작업 12개, 마지막 통합 작업 1개다.

## 이 계획에서 정한 것

앞 단계에서 정하지 않은 구현 수준의 선택이다. 사용자가 계획과 함께 확정했다.

| 번호 | 선택 | 이유 |
|---|---|---|
| P1 | DB 접근은 JPA가 아니라 SQL을 직접 쓰는 Spring JDBC로 한다. 스키마는 Flyway로 관리한다. | 고객 락, 추가만 가능한 기록, 조건부 유일 제약이 코드에 그대로 드러난다. JPA의 변경 감지는 확정 금액을 뜻하지 않게 고칠 수 있다. |
| P2 | 여러 모듈에 걸친 금액 거래를 `finance` 안에서 `issuance`, `settlement`, `adjustment`, `refund`로 나눈다. | 한 패키지에 두면 병렬 작업이 같은 파일을 고친다. |
| P3 | 복원 여부는 DB 밖의 설정값 "복구 번호"로 판단한다. 복원 절차에서 이 번호를 올리고, DB에 저장된 번호와 다르면 결제와 환불 요청을 막는다. 대조를 끝내고 사람이 켤 때 DB의 번호를 맞춘다. | 스위치를 DB에만 두면 백업을 되돌릴 때 스위치도 "켜짐"으로 돌아간다(R08-06). 번호를 올리는 일은 사람이 하므로 복원 절차 문서에 첫 순서로 적는다. |
| P4 | 첫 구현은 API까지다. 화면이 필요한 검수는 API 응답으로 확인한다. | 구조 결정 A07. |
| P5 | R09-05, R10-03, R10-04, R10-05는 이번에 구현하지 않는다. | 사용자 결정 Q28. |
| P6 | 연체 알림(`MARK_OVERDUE`)은 3-1이, 채권의 이의 제기 표시와 해제(`SET_DISPUTE`)는 2-2가 맡는다. | 연체 알림은 회수 일정과 함께 돌고, 이의 제기 표시는 입금 충당 대상을 고를 때 쓴다(Q20). |

## 단계

| 단계 | 작업 | 방식 |
|---|---|---|
| 0 | 0-1 뼈대, 스키마, 공통 계약<br>0-2 거래 실행 틀과 승인 | 순서대로, 혼자 |
| 1 | 1-1 요금제와 구독 계약<br>1-2 회차와 금액 계산<br>1-3 채권 원장<br>1-4 수납 기록 | 병렬 4개 |
| 2 | 2-1 청구 확정<br>2-2 수납 반영과 충당<br>2-3 조정, 취소, 상각<br>2-4 외부 전달과 수신 | 병렬 4개 |
| 3 | 3-1 결제와 재시도<br>3-2 환불과 강제 취소<br>3-3 대사와 복원 뒤 점검<br>3-4 조회 | 병렬 4개 |
| 마지막 (4) | 4-1 통합과 검증 | 혼자 |

```mermaid
flowchart LR
    0_1["0-1 뼈대, 스키마, 공통 계약"]
    0_2["0-2 거래 실행 틀과 승인"]
    1_1["1-1 요금제와 구독 계약"]
    1_2["1-2 회차와 금액 계산"]
    1_3["1-3 채권 원장"]
    1_4["1-4 수납 기록"]
    2_1["2-1 청구 확정"]
    2_2["2-2 수납 반영과 충당"]
    2_3["2-3 조정, 취소, 상각"]
    2_4["2-4 외부 전달과 수신"]
    3_1["3-1 결제와 재시도"]
    3_2["3-2 환불과 강제 취소"]
    3_3["3-3 대사와 복원 뒤 점검"]
    3_4["3-4 조회"]
    4_1["4-1 통합과 검증"]
    0_1 --> 0_2
    0_2 --> 1_1
    0_2 --> 1_2
    0_2 --> 1_3
    0_2 --> 1_4
    1_1 --> 2_1
    1_2 --> 2_1
    1_3 --> 2_1
    1_3 --> 2_2
    1_4 --> 2_2
    1_2 --> 2_3
    1_3 --> 2_3
    1_4 --> 2_3
    0_2 --> 2_4
    2_1 --> 3_1
    2_2 --> 3_1
    2_4 --> 3_1
    2_2 --> 3_2
    2_3 --> 3_2
    2_4 --> 3_2
    2_2 --> 3_3
    2_4 --> 3_3
    2_1 --> 3_4
    2_2 --> 3_4
    2_3 --> 3_4
    3_1 --> 4_1
    3_2 --> 4_1
    3_3 --> 4_1
    3_4 --> 4_1
```

## 모든 작업에 적용하는 것

- 맡은 경로만 고친다. `*/application/port/`, `common/`, `src/main/resources/`, 빌드 파일은 0단계 뒤에 고치지 않는다. 바꿔야 하면 멈추고 보고한다.
- 금액을 바꾸는 처리는 모두 0-2의 거래 실행기를 지난다. 외부 호출은 트랜잭션 밖에서 한다.
- 아직 병합되지 않은 모듈은 `src/testFixtures/`의 메모리 구현으로 대신한다. 병합한 뒤에는 실제 구현으로 전체 테스트를 다시 돌린다.
- 액션을 구현한 메서드에 `@TlaAction`, 규칙을 확인하는 테스트에 `@TlaInvariant`를 붙인다. 한 메서드가 여러 명세의 액션을 구현하면 모두 적는다.
- 규칙마다 테스트를 쓴다. 명세의 잘못된 설계(`RNN_bad_*.cfg`)가 보여 주는 순서를 그 규칙의 테스트로 옮긴다.
- 경합은 실제 PostgreSQL에서 독립된 연결 두 개 이상으로 시험한다. 시각은 고정 시계를 쓴다.

## 작업

경로에서 `…/`는 `com/example/subscription/`이다.

### 0-1 뼈대, 스키마, 공통 계약

빌드 설정, 모든 테이블과 제약, 모듈 사이의 인터페이스와 이벤트, 금액·날짜 타입, Tla 애노테이션, 가짜 결제사, 테스트 기반을 만든다. 업무 동작은 없다.

- 구현할 액션: 없음
- 지킬 규칙: 스키마 제약으로 여러 규칙을 돕지만 맡은 규칙은 없음
- 고칠 파일:
  - build.gradle.kts, settings.gradle.kts, gradle/, gradlew*, .gitignore, compose.yaml
  - src/main/resources/ (application.yml, db/migration/)
  - `src/main/java/…/SubscriptionApplication.java`
  - src/main/java/…/common/ (Money, BusinessDate, ID, 오류 코드, tla/ 애노테이션, 보안 설정)
  - src/main/java/…/*/application/port/ (모든 모듈의 인터페이스와 이벤트)
  - src/main/java/…/payment/adapter/pg/ (결제사 인터페이스 구현인 가짜 결제사)
  - src/testFixtures/ (PostgreSQL 컨테이너, 고정 시계, 인터페이스의 메모리 구현)
  - src/test/java/…/common/, src/test/java/…/architecture/ (모듈 의존 방향과 스키마 제약 테스트)
- 먼저 끝나야 할 작업: 없음
- 완료 조건: 빌드와 스키마 적용이 된다. TD-13.3의 제약마다 어기는 SQL이 거부되는 테스트가 통과한다. 애플리케이션 DB 계정이 확정 문서와 변동 기록을 UPDATE·DELETE할 수 없다. 모듈이 다른 모듈의 `application/port` 밖을 참조하면 구조 테스트가 실패한다.

### 0-2 거래 실행 틀과 승인

모든 금액 거래가 지나는 실행기: 요청 번호 확인 → 마감 확인 → 고객 락 → 업무 처리 → 변경 이력과 Outbox 저장을 한 트랜잭션으로 묶는다. 승인 요청·승인·실행도 여기에 둔다. 외부 요청 차단 스위치도 포함한다.

- 구현할 액션: R03 `OperatorSends`, R06 `Begin`·`Commit`, R07 `Approve`·`Stale`·`Done`
- 지킬 규칙: R03-08, R06-03, R07-07
- 고칠 파일:
  - `src/main/java/…/finance/operation/`
  - `src/main/java/…/finance/approval/`
  - `src/main/java/…/finance/externalgate/`
  - `src/test/java/…/finance/operation/`
  - `src/test/java/…/finance/approval/`
  - `src/test/java/…/finance/externalgate/`
- 먼저 끝나야 할 작업: 0-1
- 완료 조건: 같은 요청 번호를 동시에 두 번 보내도 한 번만 처리되고 같은 결과를 돌려준다. 내용이 다르면 거부한다. 처리 도중 예외가 나면 거래, 이력, Outbox가 모두 없다. 자기 승인, 승인 뒤 바뀐 잔액, 승인 재사용이 거부된다.

### 1-1 요금제와 구독 계약

요금제·정책 버전 발행, 구독 상태, 예약 변경과 미리보기(추가 청구의 납부기한 포함, Q33), 이용정지와 해제. 보류된 예약 변경의 목록 조회와 처리 API를 포함한다(Q32). 처리는 새 예상 결과를 다시 확인받아 적용하는 것과 취소하는 것이다(Q36).

- 구현할 액션: R01 `StopSale`·`Start`·`Schedule`·`Withdraw`·`Reconfirm`·`Apply`·`Suspend`·`Restore`, R02 `ChangeAnchor`·`Downgrade`, R04 `ChangeSub`
- 지킬 규칙: R01-01, R01-02, R01-03, R01-04, R01-05, R01-06, R01-08, R04-06
- 고칠 파일:
  - `src/main/java/…/catalog/`
  - `src/main/java/…/subscription/`
  - `src/test/java/…/catalog/`
  - `src/test/java/…/subscription/`
- 먼저 끝나야 할 작업: 0-2
- 완료 조건: UAT-02, 03, 12의 구독 부분이 통과한다. 예약 취소와 적용이 동시에 일어나도 둘 중 하나만 성립한다. 보류된 변경은 다시 확인받기 전에는 적용되지 않고, 다시 확인받으면 원래 적용일로 적용된다(Q36).

### 1-2 회차와 금액 계산

날짜 계산, 할인·일할·반올림, 회차 생성과 결제 예정일 변경(납부기한까지만, Q35), 청구서·산정 근거의 저장과 조회.

- 구현할 액션: R02 `MoveCollect`, R03 `CreateCycle`·`MoveBillDate`
- 지킬 규칙: R01-07, R02-01, R02-02, R02-03, R02-04, R02-06, R02-07, R02-08, R03-01, R07-01
- 고칠 파일:
  - `src/main/java/…/billing/`
  - `src/test/java/…/billing/`
- 먼저 끝나야 할 작업: 0-2
- 완료 조건: UAT-01, 04, 05의 계산 부분이 통과한다. 윤년과 모든 기준일(1~31)에 대해 회차가 빈틈없이 이어지고, 무작위 할인에서 금액이 0원 이상이다. 자동결제 예정일을 납부기한 당일로는 옮길 수 있고 그 뒤로는 옮길 수 없다(Q35).

### 1-3 채권 원장

채권 개시, 변동 기록 추가, 잔액 갱신, 납부기한 연장(미수잔액이 0원일 때만, Q33), 완납·연체 판정, 과거 잔액 조회, 월 마감.

- 구현할 액션: R08 `Post`·`Close`
- 지킬 규칙: R04-05, R05-08, R08-01, R08-02, R08-03, R08-04
- 고칠 파일:
  - `src/main/java/…/receivables/`
  - `src/test/java/…/receivables/`
- 먼저 끝나야 할 작업: 0-2
- 완료 조건: UAT-14의 잔액 부분이 통과한다. 마감과 거래가 동시에 일어나도 마감된 날짜에 기록이 추가되지 않는다. 기록의 합과 저장된 잔액이 항상 같다.

### 1-4 수납 기록

수납 등록과 고객 확인, 충당 내역과 수납금 변동의 저장, 미충당 금액 계산, 환불 예약 금액.

- 구현할 액션: R05 `RecordReceipt`·`Identify`·`Save`
- 지킬 규칙: R05-01, R05-02, R05-05, R05-06, R05-07
- 고칠 파일:
  - `src/main/java/…/collections/`
  - `src/test/java/…/collections/`
- 먼저 끝나야 할 작업: 0-2
- 완료 조건: 고객을 모르는 수납은 저장되지만 충당되지 않는다. 충당과 취소를 반복해도 수납별 합이 받은 금액을 넘지 않는다.

### 2-1 청구 확정

회차 확정과 채권 발생을 한 트랜잭션으로 처리한다. 밀린 회차 따라잡기, 즉시 업그레이드의 추가 청구를 포함한다. 기한이 지난 회차의 추가 청구는 직전 미수잔액이 0원일 때만 납부기한을 늦춘다(Q33). 추가 청구 뒤에는 자동결제를 다시 예약한다(Q34). 이용 중이 아닌 구독은 확정할 회차가 없으므로, 확정 작업이 돌 때마다 `ScheduledChanges.applyCancellationsWithoutBilling`을 불러 해지할 날이 된 구독을 해지한다.

- 구현할 액션: R01 `Invoice`, R02 `Finalize`·`Upgrade`, R03 `Look`·`Issue`
- 지킬 규칙: R02-05, R02-10, R03-02
- 고칠 파일:
  - `src/main/java/…/finance/issuance/`
  - `src/test/java/…/finance/issuance/`
- 먼저 끝나야 할 작업: 1-1, 1-2, 1-3
- 완료 조건: UAT-04, 06이 통과한다. 작업 프로세스 두 개가 같은 회차를 확정해도 원본은 하나다. 보류된 변경이 있으면 확정하지 않고, 다시 확인받아 적용한 뒤에는 밀린 회차를 바뀐 조건으로 확정한다(Q36). 며칠 멈춘 뒤 빠진 회차가 없다. 연체 중에 업그레이드해도 연체가 풀리지 않고, 모두 낸 뒤 업그레이드하면 추가 금액의 기한이 7일 뒤이고(Q33) 자동결제가 추가 청구일에 다시 예약된다(Q34). 일시정지나 이용정지 중인 구독도 해지일에 해지된다.

### 2-2 수납 반영과 충당

확인된 돈의 수납과 충당을 한 트랜잭션으로 처리한다. 계좌입금, 카드 성공, 여러 채권 충당, 충당 취소. 채권의 이의 제기 표시와 해제를 포함한다(P6). 표시는 `ReceivableLedger.setDisputed`로 바꾼다.

- 구현할 액션: R03 `Record`·`Deposit`, R04 `Deposit`, R05 `Allocate`·`Cancel`, R07 `Receive`·`Allocate`·`Unallocate`
- 지킬 규칙: R03-05, R03-07, R05-03, R05-04, R08-05
- 고칠 파일:
  - `src/main/java/…/finance/settlement/`
  - `src/test/java/…/finance/settlement/`
- 먼저 끝나야 할 작업: 1-3, 1-4
- 완료 조건: UAT-09, 10, 13이 통과한다. 같은 외부 거래를 동시에 여러 번 반영해도 수납은 하나다. 두 담당자가 동시에 충당해도 한도를 넘지 않는다. 이의 제기를 표시하거나 풀면 처리자와 사유가 남고 금액은 바뀌지 않는다.

### 2-3 조정, 취소, 상각

감액, 청구 취소와 재발행, 상각과 상각 취소. 넘치는 금액은 상각, 최근 충당 순서로 되돌린다(Q05).

- 구현할 액션: R02 `Credit`, R03 `Void`·`Reissue`, R07 `RunCredit`·`RunWriteOff`·`ReverseWriteOff`
- 지킬 규칙: R02-09, R03-06, R07-02, R07-03, R07-05, R07-06
- 고칠 파일:
  - `src/main/java/…/finance/adjustment/`
  - `src/test/java/…/finance/adjustment/`
- 먼저 끝나야 할 작업: 1-2, 1-3, 1-4
- 완료 조건: UAT-15, 17과 UAT-11의 감액 부분이 통과한다. 재발행을 동시에 두 번 요청해도 대체 청구는 하나다.

### 2-4 외부 전달과 수신

Outbox 전달과 재시도, 담당자 목록, 웹훅 수신함, 고객 알림 기록.

- 구현할 액션: R06 `Deliver`·`DeliveryFails`·`Operator`
- 지킬 규칙: R06-04, R06-05, R06-06
- 고칠 파일:
  - `src/main/java/…/integration/`
  - `src/test/java/…/integration/`
- 먼저 끝나야 할 작업: 0-2
- 완료 조건: UAT-16의 전달 부분이 통과한다. 전달 직후 죽으면 같은 이벤트 번호로 다시 보낸다. 다섯 번 실패하면 담당자 목록에 오르고 금액은 그대로다.

### 3-1 결제와 재시도

결제 시도의 준비·전송·결과 확인, 미확인 조회, 재시도 일정, 끝난 회수의 재시작(Q34), 결제수단 변경, 회수 중단, 연체 알림(P6).

- 구현할 액션: R03 `NewAttempt`·`Timeout`·`Learn`, R04 `Prepare`·`Dispatch`·`Fail`·`Timeout`·`Learn`·`StopCollection`·`ChangeCard`, R08 `Charge`, R09 `CardPays`
- 지킬 규칙: R03-03, R03-04, R04-01, R04-02, R04-03, R04-04, R04-07
- 고칠 파일:
  - `src/main/java/…/payment/domain/`
  - `src/main/java/…/payment/application/`
  - `src/main/java/…/payment/adapter/web/`
  - `src/main/java/…/payment/adapter/db/`
  - `src/main/java/…/payment/adapter/worker/`
  - `src/test/java/…/payment/domain/`
  - `src/test/java/…/payment/application/`
  - `src/test/java/…/payment/adapter/web/`
  - `src/test/java/…/payment/adapter/db/`
  - `src/test/java/…/payment/adapter/worker/`
- 먼저 끝나야 할 작업: 2-1, 2-2, 2-4
- 완료 조건: UAT-07, 08이 통과한다. 결제사가 승인한 뒤 응답이 사라지거나, 보내기 직전·직후에 프로세스가 죽어도 두 번 출금하지 않는다. 끝난 회수를 다시 시작해도 한 채권에서 보낸 결제의 합이 한도를 넘지 않고, 남은 횟수가 없으면 보내지 않는다(Q34). 납부기한 다음 날 미수가 남은 채권에 연체 알림이 나가고, 같은 기한으로 두 번 나가지 않는다.

### 3-2 환불과 강제 취소

환불 금액 묶기, 전송, 결과 확인, 차지백 반영.

- 구현할 액션: R07 `RequestRefund`·`RefundTimeout`·`RefundConfirmed`·`RefundRejected`·`Chargeback`
- 지킬 규칙: R07-04, R07-08
- 고칠 파일:
  - `src/main/java/…/finance/refund/`
  - `src/test/java/…/finance/refund/`
- 먼저 끝나야 할 작업: 2-2, 2-3, 2-4
- 완료 조건: UAT-11, 18이 통과한다. 결과를 모르는 환불 금액은 충당과 다른 환불에 쓰이지 않는다.

### 3-3 대사와 복원 뒤 점검

외부 거래 등록과 비교, 차이 건 관리, 정산금 구분, 복원 뒤 대조와 자동결제 재개.

- 구현할 액션: R08 `Reconcile`·`TurnOn`, R09 `BookSettlement`·`BookDeposit`
- 지킬 규칙: R08-06, R09-01, R09-02, R09-03, R09-04
- 고칠 파일:
  - `src/main/java/…/reconciliation/`
  - `src/test/java/…/reconciliation/`
- 먼저 끝나야 할 작업: 2-2, 2-4
- 완료 조건: UAT-16의 비교 부분이 통과한다. DB를 이전 백업으로 되돌리고 시작하면 결제와 환불 요청이 나가지 않고, 대조를 끝내고 사람이 켜야 나간다.

### 3-4 조회

고객 청구 요약, 운영 목록과 합계, 상태 구분 표시. 다른 모듈의 테이블은 읽기만 한다. 저장 시각(`knownAt`)으로 과거를 조회할 때는 진행 중인 거래가 끝난 뒤에 읽는다. 고객 하나는 `Operations.awaitInProgress`가 기다려 주고, 여러 고객의 합계를 기다리는 방법은 아직 공통 계약에 없으므로 시작하기 전에 정한다.

- 구현할 액션: 없음
- 지킬 규칙: R06-01, R06-02, R10-01, R10-02
- 고칠 파일:
  - `src/main/java/…/reporting/`
  - `src/test/java/…/reporting/`
- 먼저 끝나야 할 작업: 2-1, 2-2, 2-3
- 완료 조건: 고객 화면 금액이 원장 계산과 같다. 회수액, 상각액, 미충당 수납금이 섞이지 않는다. 다른 고객의 자료가 조회되지 않는다.

### 4-1 통합과 검증

문서, 명세 대응표, 이름 대응 테스트를 만들고 전체를 검증한다.

- 구현할 액션: 없음
- 지킬 규칙: 모든 규칙의 테스트가 있는지 확인
- 고칠 파일:
  - `README.md`
  - `docs/spec-mapping.md`
  - CLAUDE.md (명령)
  - src/test/java/…/e2e/ (UAT-01~18)
  - src/test/java/…/spec/ (이름 대응 테스트)
- 먼저 끝나야 할 작업: 3-1, 3-2, 3-3, 3-4
- 완료 조건: UAT-01~18의 API로 확인할 수 있는 부분, 전체 테스트, `spec/tlc.sh`가 모두 통과한다. 명세의 불변식과 속성마다 `@TlaInvariant` 테스트가 있고, "구현 없음"이 아닌 액션마다 `@TlaAction`이 있다.

## 액션 배정 확인

명세에서 상태를 바꾸는 식을 모두 적었다. `Record`, `Fail`, `Save`, `Done`은 다른 액션이 함께 쓰는 부분이다.

| 명세 | 액션 | 작업 |
|---|---|---|
| R01 | `Tick` | 구현 없음 (환경: 시간) |
| R01 | `StopSale` | 1-1 |
| R01 | `Choose` | 구현 없음 (환경: 고객이 화면에서 고르는 일) |
| R01 | `Start` | 1-1 |
| R01 | `BulkUpdate` | 구현 없음 (잘못된 설계에만 있음) |
| R01 | `EditVersion` | 구현 없음 (잘못된 설계에만 있음) |
| R01 | `Schedule` | 1-1 |
| R01 | `Withdraw` | 1-1 |
| R01 | `Reconfirm` | 1-1 |
| R01 | `Disturb` | 구현 없음 (환경: 다른 거래로 금액이 달라지는 일) |
| R01 | `Pick` | 구현 없음 (잘못된 설계에만 있음) |
| R01 | `Apply` | 1-1 |
| R01 | `Suspend` | 1-1 |
| R01 | `Restore` | 1-1 |
| R01 | `Invoice` | 2-1 |
| R02 | `Tick` | 구현 없음 (환경: 시간) |
| R02 | `Finalize` | 2-1 |
| R02 | `ChangeAnchor` | 1-1 |
| R02 | `MoveCollect` | 1-2 |
| R02 | `Upgrade` | 2-1 |
| R02 | `Downgrade` | 1-1 |
| R02 | `Credit` | 2-3 |
| R02 | `Overwrite` | 구현 없음 (잘못된 설계에만 있음) |
| R03 | `CreateCycle` | 1-2 |
| R03 | `MoveBillDate` | 1-2 |
| R03 | `Look` | 2-1 |
| R03 | `Issue` | 2-1 |
| R03 | `Void` | 2-3 |
| R03 | `Reissue` | 2-3 |
| R03 | `Record` | 2-2 |
| R03 | `NewAttempt` | 3-1 |
| R03 | `PgProcess` | 구현 없음 (환경: 결제사) |
| R03 | `Timeout` | 3-1 |
| R03 | `PgCorrects` | 구현 없음 (환경: 결제사) |
| R03 | `Learn` | 3-1 |
| R03 | `Deposit` | 2-2 |
| R03 | `OperatorSends` | 0-2 |
| R04 | `Tick` | 구현 없음 (환경: 시간) |
| R04 | `Prepare` | 3-1 |
| R04 | `Dispatch` | 3-1 |
| R04 | `PgProcess` | 구현 없음 (환경: 결제사) |
| R04 | `Fail` | 3-1 |
| R04 | `Timeout` | 3-1 |
| R04 | `Learn` | 3-1 |
| R04 | `NotifyFromMemory` | 구현 없음 (잘못된 설계에만 있음) |
| R04 | `Crash` | 구현 없음 (환경: 장애) |
| R04 | `Deposit` | 2-2 |
| R04 | `StopCollection` | 3-1 |
| R04 | `ChangeCard` | 3-1 |
| R04 | `ChangeSub` | 1-1 |
| R05 | `BankConfirms` | 구현 없음 (환경: 은행) |
| R05 | `RecordReceipt` | 1-4 |
| R05 | `Identify` | 1-4 |
| R05 | `Read` | 구현 없음 (잘못된 설계에만 있음) |
| R05 | `Save` | 1-4 |
| R05 | `Allocate` | 2-2 |
| R05 | `Cancel` | 2-2 |
| R05 | `SaveApplied` | 구현 없음 (잘못된 설계에만 있음) |
| R05 | `MarkPaid` | 구현 없음 (잘못된 설계에만 있음) |
| R06 | `Begin` | 0-2 |
| R06 | `SendEarly` | 구현 없음 (잘못된 설계에만 있음) |
| R06 | `Commit` | 0-2 |
| R06 | `AuditLater` | 구현 없음 (잘못된 설계에만 있음) |
| R06 | `SendFromMemory` | 구현 없음 (잘못된 설계에만 있음) |
| R06 | `Crash` | 구현 없음 (환경: 장애) |
| R06 | `Deliver` | 2-4 |
| R06 | `DeliverAckLost` | 구현 없음 (환경: 장애) |
| R06 | `DeliveryFails` | 2-4 |
| R06 | `Operator` | 2-4 |
| R06 | `Toggle` | 구현 없음 (환경: 외부 시스템의 상태) |
| R07 | `Receive` | 2-2 |
| R07 | `Allocate` | 2-2 |
| R07 | `Unallocate` | 2-2 |
| R07 | `Approve` | 0-2 |
| R07 | `Stale` | 0-2 |
| R07 | `Done` | 0-2 |
| R07 | `RunCredit` | 2-3 |
| R07 | `RunWriteOff` | 2-3 |
| R07 | `ReverseWriteOff` | 2-3 |
| R07 | `RequestRefund` | 3-2 |
| R07 | `RefundTimeout` | 3-2 |
| R07 | `RefundConfirmed` | 3-2 |
| R07 | `RefundRejected` | 3-2 |
| R07 | `Chargeback` | 3-2 |
| R08 | `Tick` | 구현 없음 (환경: 시간) |
| R08 | `Close` | 1-3 |
| R08 | `Read` | 구현 없음 (잘못된 설계에만 있음) |
| R08 | `Post` | 1-3 |
| R08 | `FixRow` | 구현 없음 (잘못된 설계에만 있음) |
| R08 | `Charge` | 3-1 |
| R08 | `RestoreBackup` | 구현 없음 (환경: 장애) |
| R08 | `Reconcile` | 3-3 |
| R08 | `TurnOn` | 3-3 |
| R09 | `CardPays` | 3-1 |
| R09 | `PgSettles` | 구현 없음 (환경: 결제사) |
| R09 | `CustomerDeposits` | 구현 없음 (환경: 고객) |
| R09 | `BookSettlement` | 3-3 |
| R09 | `BookDeposit` | 3-3 |

액션 98개 중 68개를 구현하고 30개는 구현하지 않는다. 두 작업에 배정된 액션과 빠진 액션은 없다.

## 규칙 배정 확인

| 작업 | 규칙 |
|---|---|
| 0-2 | R03-08, R06-03, R07-07 |
| 1-1 | R01-01, R01-02, R01-03, R01-04, R01-05, R01-06, R01-08, R04-06 |
| 1-2 | R01-07, R02-01, R02-02, R02-03, R02-04, R02-06, R02-07, R02-08, R03-01, R07-01 |
| 1-3 | R04-05, R05-08, R08-01, R08-02, R08-03, R08-04 |
| 1-4 | R05-01, R05-02, R05-05, R05-06, R05-07 |
| 2-1 | R02-05, R02-10, R03-02 |
| 2-2 | R03-05, R03-07, R05-03, R05-04, R08-05 |
| 2-3 | R02-09, R03-06, R07-02, R07-03, R07-05, R07-06 |
| 2-4 | R06-04, R06-05, R06-06 |
| 3-1 | R03-03, R03-04, R04-01, R04-02, R04-03, R04-04, R04-07 |
| 3-2 | R07-04, R07-08 |
| 3-3 | R08-06, R09-01, R09-02, R09-03, R09-04 |
| 3-4 | R06-01, R06-02, R10-01, R10-02 |
| 다음 출시 (Q28) | R09-05, R10-03, R10-04, R10-05 |

규칙 71개가 한 번씩 배정됐다.
