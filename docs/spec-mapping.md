# 명세와 코드의 대응

`SpecMappingTest`가 명세(`spec/`), [요구사항](requirements.md), [계획](plan.md), 코드의 애너테이션을 읽어 만든다. 직접 고치지 않는다.
어긋나면 테스트가 실패한다. 다시 만드는 명령은 `UPDATE_SPEC_MAPPING=1 ./gradlew test --tests '*SpecMappingTest'`다.

- 액션: `@TlaAction`을 붙인 메서드. 하나가 메서드 하나나 DB 트랜잭션 하나다.
- 변수와 상수: `@TlaVariable`, `@TlaConstant`를 붙인 필드, 메서드, 타입. 명세에만 필요한 것은 싣지 않는다.
- 불변식과 속성: 안전한 모델이 검사하는 것과 `@TlaInvariant`를 붙인 테스트.

## R01 요금제 버전, 구독 상태, 예약 변경

| 액션 | 코드 |
|---|---|
| `Apply` | `ChangeService.apply` |
| `BulkUpdate` | 구현 없음 (잘못된 설계에만 있음) |
| `Choose` | 구현 없음 (환경: 고객이 화면에서 고르는 일) |
| `Disturb` | 구현 없음 (환경: 다른 거래로 금액이 달라지는 일) |
| `EditVersion` | 구현 없음 (잘못된 설계에만 있음) |
| `Invoice` | `CycleIssuance.issue` |
| `Pick` | 구현 없음 (잘못된 설계에만 있음) |
| `Reconfirm` | `ChangeService.confirmAgain` |
| `Restore` | `ChangeService.resume`<br>`SubscriptionService.restore`<br>`SubscriptionService.restoreAfterArrears` |
| `Schedule` | `ChangeService.schedule` |
| `Start` | `SubscriptionService.start` |
| `StopSale` | `CatalogService.stopSale` |
| `Suspend` | `SubscriptionService.suspend`<br>`SubscriptionService.suspendForArrears` |
| `Tick` | 구현 없음 (환경: 시간) |
| `Withdraw` | `ChangeService.withdraw` |

| 변수 | 코드 |
|---|---|
| `chg` | `ScheduledChange` |
| `invoices` | `BillingRecords.invoicesOf` |
| `sub` | `State` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R01_01_StartOnlyOnSale` | `CatalogServiceTest.R01_01_고른_뒤에_판매가_중지되면_시작할_수_없다`<br>`CatalogServiceTest.R01_01_판매_상태를_확인한_거래가_끝날_때까지_판매가_중지되지_않는다` |
| `R01_02_NewPriceOnlyForTarget` | `CatalogServiceTest.R01_02_UAT_03_신규_가격은_적용_시작일부터_새로_가입한_고객에게만_적용된다` |
| `R01_04_AppliedBeforeInvoice` | `ChangeServiceTest.R01_04_적용할_변경이_남았으면_회차를_확정하기_전에_알_수_있다`<br>`ChangeServiceTest.R01_04_회차가_밀렸으면_뒤_회차의_변경을_먼저_적용하지_않는다`<br>`ChangeServiceTest.R01_06_보류된_변경은_새_결과를_다시_확인받아야_적용되고_적용일은_원래대로다`<br>`CycleIssuanceTest.R01_04_밀린_회차마다_그_회차까지의_변경만_적용하고_확정한다`<br>`CycleIssuanceTest.R01_04_확정하기로_판단한_뒤에_변경이나_정지가_생기면_확정하지_않는다`<br>`CycleIssuanceTest.R02_10_보류된_변경이_있으면_확정하지_않고_다시_확인받은_뒤_밀린_회차를_바뀐_조건으로_확정한다` |
| `R01_04_AppliedOnceUnlessCancelled` | `ChangeRaceTest.R01_04_보류된_변경의_취소와_재확인이_동시에_일어나면_취소한_것은_적용되지_않는다`<br>`ChangeRaceTest.R01_04_적용하려고_읽은_뒤에_취소되면_적용하지_않는다`<br>`ChangeRaceTest.R01_04_취소를_기다리는_동안_적용되면_취소되지_않는다`<br>`ChangeRaceTest.R01_04_취소와_적용이_동시에_일어나면_하나만_성립한다`<br>`ChangeServiceTest.R01_04_적용일_전에는_적용하지_않고_적용일에_한_번만_적용한다`<br>`ChangeServiceTest.R01_04_취소한_예약은_적용되지_않는다` |
| `R01_05_AllowedTransitions` | `SubscriptionServiceTest.R01_05_정지와_해제와_재개는_허용된_상태에서만_된다`<br>`SubscriptionServiceTest.R01_05_해지된_구독은_미납을_모두_내도_되살아나지_않는다` |
| `R01_06_AppliedAsPreviewed` | `ChangeServiceTest.R01_06_다시_확인받은_뒤에_또_달라지면_다시_보류하고_몇_번이든_다시_확인받을_수_있다`<br>`ChangeServiceTest.R01_06_보류된_변경은_새_결과를_다시_확인받아야_적용되고_적용일은_원래대로다`<br>`ChangeServiceTest.R01_06_어제_확인한_재개는_오늘_적용되지_않는다`<br>`ChangeServiceTest.R01_06_예약한_뒤_예상_결과가_달라졌으면_적용하지_않고_담당자를_기다린다`<br>`ChangeServiceTest.R01_06_확인한_뒤_수납으로_납부기한이_달라졌으면_업그레이드하지_않는다`<br>`ChangeServiceTest.R01_06_확인한_뒤_예상_결과가_달라졌으면_예약하지_않는다` |
| `R01_07_InvoiceUnchanged` | `BillingCommandServiceTest.R07_01_R01_07_추가_청구와_차감과_취소를_해도_확정한_문서는_그대로다` |

## R02 회차의 날짜와 금액

| 액션 | 코드 |
|---|---|
| `ChangeAnchor` | `ChangeService.apply` |
| `Credit` | `CreditAction.execute` |
| `Downgrade` | `ChangeService.apply` |
| `Finalize` | `CycleIssuance.issue` |
| `MoveCollect` | `BillingCommandService.moveCollectionDate` |
| `Overwrite` | 구현 없음 (잘못된 설계에만 있음) |
| `Tick` | 구현 없음 (환경: 시간) |
| `Upgrade` | `ImmediateUpgrade.upgrade` |

| 변수 | 코드 |
|---|---|
| `cycles` | `BillingRecords.cyclesOf` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R02_02_BoundaryFollowsAnchor` | `StandardCycleCalculatorTest.R02_02_UAT_01_1월_31일_가입의_다음_청구일은_2월_말일과_3월_31일이다`<br>`StandardCycleCalculatorTest.R02_02_모든_기준일에서_회차가_빈틈없이_이어지고_끝은_기준일이다`<br>`StandardCycleCalculatorTest.R02_02_어느_날에_기준일을_바꿔도_보정_회차_뒤로_새_기준일을_따른다` |
| `R02_03_CollectByDue` | `BillingControllerTest.R02_03_예정일은_납부기한_당일까지만_옮긴다` |
| `R02_03_CollectDateOnly` | `BillingControllerTest.R02_03_R03_01_확정하기_전에_예정일을_옮겨도_이용기간과_납부기한과_번호는_그대로다`<br>`BillingControllerTest.R02_03_확정한_회차의_예정일을_옮겨도_이용기간과_납부기한은_그대로다` |
| `R02_05_ChangeRecordedOnce` | `ImmediateUpgradeTest.R02_05_다음_회차부터_내린_금액은_다음_회차_반영으로만_기록된다`<br>`ImmediateUpgradeTest.R02_05_즉시_올린_차액은_추가_청구로만_한_번_기록되고_다음_회차에_더해지지_않는다`<br>`IssuanceRaceTest.R02_05_같은_업그레이드를_동시에_두_번_요청해도_추가_청구는_하나다` |
| `R02_07_DiscountWithinBase` | `StandardCycleCalculatorTest.R02_07_R02_08_무작위_할인에서도_0원_이상이고_항목의_합이_금액이다`<br>`StandardCycleCalculatorTest.R02_07_정액_할인이_요금보다_커도_0원까지만_뺀다` |
| `R02_09_OnlyAdjustmentsChangeAmount` | `AddChargeTest.R02_09_확정한_금액은_추가_청구_문서와_거래로만_늘고_원본은_그대로다`<br>`CreditTest.R02_09_승인을_실행하기_전에는_금액이_바뀌지_않는다`<br>`CreditTest.R02_09_확정한_금액은_차감_문서와_거래로만_바뀌고_원본은_그대로다`<br>`ImmediateUpgradeTest.R02_05_즉시_올린_차액은_추가_청구로만_한_번_기록되고_다음_회차에_더해지지_않는다`<br>`ReverseCreditTest.R07_06_정정이_원래_감액을_가리키고_원본과_감액_문서는_그대로다` |
| `R02_10_CatchesUp` | `CycleIssuanceTest.R02_10_보류된_변경이_있으면_확정하지_않고_다시_확인받은_뒤_밀린_회차를_바뀐_조건으로_확정한다`<br>`CycleIssuanceTest.R02_10_오래_멈췄다_살아나면_밀린_회차를_빠짐없이_확정하고_기한은_확정일부터_센다` |
| `R02_10_DueNotBeforeIssue` | `CycleIssuanceTest.R02_10_오래_멈췄다_살아나면_밀린_회차를_빠짐없이_확정하고_기한은_확정일부터_센다` |
| `R02_10_NoGapNoDuplicate` | `CycleIssuanceTest.R02_10_오래_멈췄다_살아나면_밀린_회차를_빠짐없이_확정하고_기한은_확정일부터_센다`<br>`IssuanceRaceTest.R03_02_여러_작업이_밀린_회차를_동시에_따라잡아도_빠지거나_두_번_확정된_회차가_없다` |

## R03 중복 청구와 중복 결제 방지

| 액션 | 코드 |
|---|---|
| `CancelReceipt` | `ReverseReceiptAction.execute` |
| `CreateCycle` | `BillingCommandService.upsertPlanned` |
| `Deposit` | `SettlementService.deposit` |
| `DepositAgain` | 구현 없음 (잘못된 설계에만 있음) |
| `Issue` | `CycleIssuance.issue` |
| `Learn` | `PaymentTransactions.learn` |
| `Look` | `CycleIssuance.nextToIssue` |
| `MoveBillDate` | `BillingCommandService.moveCollectionDate` |
| `NewAttempt` | `PaymentTransactions.startSending` |
| `OperatorSends` | `OperationRunner.execute` |
| `PgCorrects` | 구현 없음 (환경: 결제사) |
| `PgProcess` | 구현 없음 (환경: 결제사) |
| `Record` | `SettlementService.receive` |
| `Reissue` | `InvoiceCorrectionAction.reissue` |
| `Reregister` | `ReceiptLedgerService.recordAgain` |
| `Timeout` | `PaymentTransactions.markUnknown` |
| `Void` | `InvoiceCorrectionAction.voidInvoice` |

| 변수 | 코드 |
|---|---|
| `cyc` | `BillingRecords.cyclesOf` |
| `inv` | `BillingRecords.invoicesOf` |
| `st` | `PaymentAttempt.status` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R03_01_NumberStable` | `BillingCommandServiceTest.R03_01_날짜를_다시_계산해도_같은_번호의_같은_회차다`<br>`BillingControllerTest.R02_03_R03_01_확정하기_전에_예정일을_옮겨도_이용기간과_납부기한과_번호는_그대로다` |
| `R03_01_OneCyclePerPeriod` | `BillingCommandServiceTest.R03_01_날짜를_다시_계산해도_같은_번호의_같은_회차다`<br>`BillingCommandServiceTest.R03_01_동시에_만들어도_회차는_하나다`<br>`BillingCommandServiceTest.R03_01_청구일을_옮긴_뒤에도_같은_이용기간의_회차를_새로_만들_수_없다` |
| `R03_02_OneOriginal` | `CycleIssuanceTest.R03_02_확정하는_도중에_실패하면_아무것도_남지_않고_다른_구독은_확정된다`<br>`CycleIssuanceTest.UAT_06_같은_회차의_확정을_반복해도_원본과_채권은_하나다`<br>`IssuanceRaceTest.R03_02_두_작업이_모두_원본이_없음을_본_뒤에_확정해도_원본은_하나다`<br>`IssuanceRaceTest.R03_02_여러_작업이_밀린_회차를_동시에_따라잡아도_빠지거나_두_번_확정된_회차가_없다` |
| `R03_03_RetryKeepsReceivable` | `PaymentProcessorTest.R04_02_R03_03_재시도가_모두_실패하면_네_번에서_멈추고_이용을_정지하며_채권은_그대로다` |
| `R03_04_OneUnresolvedAttempt` | `DirectPaymentTest.R03_04_결과를_모르면_자동결제도_직접_납부도_새로_보내지_않고_실패로_밝혀지면_예정대로_이어_간다`<br>`PaymentConcurrencyTest.R03_04_여러_작업이_동시에_실행돼도_채권마다_한_번만_출금한다`<br>`PaymentProcessorTest.UAT_07_R03_04_R04_01_승인_뒤_응답이_사라지면_미확인으로_두고_조회한_결과로_한_번만_수납한다` |
| `R03_05_TransactionOnce` | `RefundConcurrencyTest.R03_05_취소한_입금을_서로_다른_고객으로_동시에_다시_등록해도_하나만_저장된다`<br>`ReverseReceiptTest.R03_05_취소한_입금은_그_수납을_지정해야만_한_번_다시_등록되고_처음_요청이_또_와도_되살아나지_않는다`<br>`SettlementConcurrencyTest.R03_05_같은_외부_거래를_동시에_여러_번_반영해도_수납과_충당은_하나다`<br>`SettlementConcurrencyTest.R03_05_앞선_반영이_끝나기_전에_온_같은_결제는_기다렸다가_그_수납을_돌려받는다`<br>`SettlementServiceTest.R03_05_같은_결제_결과가_거듭_와도_한_번만_수납하고_충당한다`<br>`SettlementServiceTest.R03_05_이미_반영한_거래가_다시_오면_남은_미충당이_있어도_충당하지_않는다` |
| `R03_06_ReplacesOneVoided` | `InvoiceCorrectionTest.R03_06_UAT_15_취소하고_재발행하면_대체_청구가_취소된_청구를_가리키고_받은_돈은_미충당이_된다`<br>`InvoiceCorrectionTest.R03_06_먼저_취소한_청구를_나중에_재발행하고_대체_청구도_다시_대체할_수_있다`<br>`InvoiceCorrectionTest.R03_06_승인한_뒤_다른_재발행이_끝났으면_금액이_같아도_실행되지_않는다`<br>`InvoiceCorrectionTest.R03_06_앞선_재발행이_끝나기_전에_온_재발행은_기다렸다가_실행되지_않는다`<br>`InvoiceCorrectionTest.R03_06_재발행을_동시에_실행해도_대체_청구는_하나다`<br>`InvoiceCorrectionTest.R03_06_취소하지_않았거나_이미_대체된_청구는_재발행할_수_없다` |
| `R03_07_MoneyKept` | `SettlementConcurrencyTest.UAT_10_R03_07_결제와_입금이_동시에_확인돼도_받은_돈은_모두_남고_채권은_0원까지만_준다`<br>`SettlementServiceTest.R08_05_무작위로_수납하고_충당하고_취소해도_한도와_합이_맞는다`<br>`SettlementServiceTest.UAT_10_R03_07_자동결제와_계좌입금이_겹치면_한도까지만_충당하고_나머지를_미충당으로_남긴다` |
| `R03_08_RequestOnce` | `OperationRunnerTest.R03_08_같은_번호에_내용이_다르면_거부한다`<br>`OperationRunnerTest.R03_08_같은_요청_번호를_동시에_보내도_한_번만_처리하고_같은_결과를_준다` |

## R04 재시도, 연체, 이용정지와 해지. 채권 하나의 회수 과정이다

| 액션 | 코드 |
|---|---|
| `AddCharge` | `AdditionalCharge.charge`<br>`ImmediateUpgrade.charge`<br>`InvoiceCorrectionAction.reissue` |
| `ChangeCard` | `PaymentMethodService.change` |
| `ChangeSub` | `ChangeService.apply`<br>`SubscriptionService.restore`<br>`SubscriptionService.restoreAfterArrears`<br>`SubscriptionService.suspendForArrears` |
| `Crash` | 구현 없음 (환경: 장애) |
| `CustomerPays` | `CustomerPaymentService.start` |
| `Deposit` | `SettlementService.deposit` |
| `Dispatch` | `PaymentTransactions.dispatch` |
| `Fail` | `PaymentTransactions.fail` |
| `Learn` | `PaymentTransactions.learn` |
| `NotifyFromMemory` | 구현 없음 (잘못된 설계에만 있음) |
| `PgProcess` | 구현 없음 (환경: 결제사) |
| `Prepare` | `PaymentTransactions.prepare` |
| `StopCollection` | `PaymentCollectionSchedule.stop` |
| `Tick` | 구현 없음 (환경: 시간) |
| `Timeout` | `PaymentTransactions.markUnknown` |

| 변수 | 코드 |
|---|---|
| `st` | `PaymentAttempt.status` |
| `stopped` | `CollectionCase.status` |
| `sub` | `State` |
| `used` | `CollectionCase.attemptsSent` |

| 상수 | 코드 |
|---|---|
| `MaxRetry` | `CollectionCase.maxAttempts` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R04_01_FailOnlyWithEvidence` | `PaymentProcessorTest.UAT_07_R03_04_R04_01_승인_뒤_응답이_사라지면_미확인으로_두고_조회한_결과로_한_번만_수납한다`<br>`PaymentProcessorTest.UAT_07_R04_01_거절_응답이_사라져도_조회한_뒤에만_실패로_확정하고_재시도한다`<br>`PaymentProcessorTest.UAT_07_R04_01_조회해도_모르면_며칠이_지나도_실패로_바꾸지_않는다` |
| `R04_02_DirectNotCounted` | `DirectPaymentTest.R04_02_직접_낸_결제가_실패해도_자동_재시도의_횟수와_날짜는_그대로다` |
| `R04_02_RetryLimit` | `CollectionScheduleTest.R04_02_끝난_회수를_몇_번_다시_시작해도_보낸_결제는_네_번을_넘지_않는다`<br>`DirectPaymentTest.R04_02_직접_낸_결제가_실패해도_자동_재시도의_횟수와_날짜는_그대로다`<br>`PaymentProcessorTest.R04_02_R03_03_재시도가_모두_실패하면_네_번에서_멈추고_이용을_정지하며_채권은_그대로다`<br>`PaymentProcessorTest.R04_02_결제수단을_바꿔도_횟수를_다시_세지_않는다` |
| `R04_04_FailureNotified` | `DirectPaymentTest.R04_04_직접_낸_결제가_실패하면_안내하지만_그_실패로_이용을_정지하지_않는다`<br>`PaymentProcessorTest.R04_04_확정_실패마다_고객_안내를_한_번_요청한다` |
| `R04_05_OverdueByDueDate` | `AdditionalChargeDueDateTest.R04_05_연체_중에_추가로_청구해도_연체가_풀리지_않는다`<br>`ReceivableLedgerTest.R04_05_납부기한이_지났고_미수가_있을_때만_연체다` |
| `R04_06_SubscriptionKeepsReceivable` | `MethodWaitTest.R04_06_마지막_재시도일까지는_정지하지_않고_다음_날_정지하며_채권은_그대로다`<br>`SubscriptionServiceTest.R04_06_UAT_12_미납인_채로_정지하고_해지해도_채권은_그대로이고_새_청구만_멈춘다` |
| `R04_07_NoSendWhenNothingToCollect` | `CollectionScheduleTest.R04_07_보낸_결제의_결과가_실패여도_중단된_회수는_다시_결제하지_않는다`<br>`DirectPaymentTest.R04_07_회수가_중단됐거나_낼_금액이_없으면_직접_낼_수_없다`<br>`PaymentConcurrencyTest.R04_07_입금이_저장되는_사이에_보내려던_결제는_기다렸다가_취소된다`<br>`PaymentConcurrencyTest.R04_07_회수를_중단하는_사이에_온_직접_납부는_기다렸다가_거부된다`<br>`PaymentProcessorTest.R04_07_받은_적이_없는_요청도_받을_돈이_없거나_중단됐으면_다시_보내지_않는다`<br>`PaymentProcessorTest.R04_07_준비한_뒤_완납되거나_중단되면_보내지_않는다` |

## R05 수납의 기록과 충당

| 액션 | 코드 |
|---|---|
| `Allocate` | `SettlementService.allocate` |
| `BankConfirms` | 구현 없음 (환경: 은행) |
| `Cancel` | `SettlementService.reverse` |
| `Identify` | `ReceiptLedgerService.identify` |
| `MarkPaid` | 구현 없음 (잘못된 설계에만 있음) |
| `Read` | 구현 없음 (잘못된 설계에만 있음) |
| `RecordReceipt` | `ReceiptLedgerService.record` |
| `Save` | `ReceiptLedgerService.save` |
| `SaveApplied` | 구현 없음 (잘못된 설계에만 있음) |

| 변수 | 코드 |
|---|---|
| `cust` | `ReceiptRepository.get` |
| `recorded` | `ReceiptRepository.get` |
| `rows` | `ReceiptRepository.allocationsOf` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R05_01_ReceiptHasEvidence` | `ReceiptConcurrencyTest.R05_01_같은_외부_거래를_동시에_등록해도_수납은_하나다`<br>`ReceiptConcurrencyTest.R05_01_앞선_등록이_끝나기_전에_온_같은_거래는_기다렸다가_그_수납을_돌려받는다`<br>`ReceiptLedgerTest.R05_01_같은_외부_거래를_다시_받으면_수납은_하나로_남는다`<br>`ReceiptLedgerTest.R05_01_확인된_거래라는_근거가_없으면_수납을_저장하지_않는다` |
| `R05_03_AllocationComplete` | `SettlementServiceTest.R05_03_모든_수기_충당에_수납과_채권과_처리자와_사유가_남는다`<br>`SettlementServiceTest.R05_03_사유나_확인된_수납이나_그_고객의_채권이_없으면_충당하지_않는다` |
| `R05_04_AppliedIsSumOfReceipts` | `SettlementConcurrencyTest.R08_05_두_담당자가_같은_채권에_동시에_충당하면_잔액을_넘는_쪽은_거부된다`<br>`SettlementServiceTest.R05_04_여러_채권_가운데_하나라도_한도를_넘으면_모두_저장하지_않는다`<br>`SettlementServiceTest.R08_05_무작위로_수납하고_충당하고_취소해도_한도와_합이_맞는다`<br>`SettlementServiceTest.UAT_09_R05_04_카드_6000원과_계좌_2000원을_충당하면_2000원이_남고_3000원을_더_받으면_1000원이_미충당이다`<br>`SettlementServiceTest.UAT_13_잘못_충당한_것을_취소하고_다시_충당하면_사유와_원래_기록이_남고_두_잔액이_맞는다` |
| `R05_05_WithinReceipt` | `ReceiptConcurrencyTest.R05_05_고객을_모르는_수납의_반환과_고객_확인_뒤_충당이_겹쳐도_한도를_지킨다`<br>`ReceiptConcurrencyTest.R05_05_두_담당자가_같은_금액을_보고_동시에_충당하면_한도를_넘는_쪽은_거부된다`<br>`ReceiptConcurrencyTest.R05_05_여러_거래가_한꺼번에_충당해도_받은_금액까지만_성공한다`<br>`ReceiptLedgerTest.R05_05_R05_07_무작위로_반복해도_한도를_지키고_기록의_합이_저장된_금액과_같다`<br>`ReceiptLedgerTest.R05_05_여러_채권에_나눠_충당해도_합이_받은_금액을_넘지_않는다`<br>`ReceiptLedgerTest.R05_05_한_거래에서_여러_번_충당해도_앞의_충당을_뺀_금액까지만_쓴다`<br>`SettlementConcurrencyTest.R08_05_두_담당자가_같은_수납을_동시에_충당하면_받은_금액을_넘는_쪽은_거부된다` |
| `R05_06_CustomerKnown` | `ReceiptConcurrencyTest.R05_06_두_고객으로_동시에_정하면_하나만_정해진다`<br>`ReceiptLedgerTest.R05_06_고객은_한_번만_정하고_다른_고객의_채권에는_충당하지_않는다`<br>`ReceiptLedgerTest.R05_06_고객을_모르는_수납은_금액이_채권과_같아도_충당하지_않고_확인한_뒤에_충당한다` |
| `R05_07_CancelWithinOriginal` | `ReceiptConcurrencyTest.R05_07_같은_충당을_동시에_취소해도_누계가_원래_금액을_넘지_않는다`<br>`ReceiptLedgerTest.R05_05_R05_07_무작위로_반복해도_한도를_지키고_기록의_합이_저장된_금액과_같다`<br>`ReceiptLedgerTest.R05_07_나눠_취소해도_누계가_원래_충당액을_넘지_않고_원래_기록이_남는다`<br>`SettlementConcurrencyTest.R05_07_같은_충당을_동시에_모두_취소해도_채권은_한_번만_되살아난다` |
| `R05_07_RowsKept` | `ReceiptLedgerTest.R05_05_R05_07_무작위로_반복해도_한도를_지키고_기록의_합이_저장된_금액과_같다`<br>`ReceiptLedgerTest.R05_07_나눠_취소해도_누계가_원래_충당액을_넘지_않고_원래_기록이_남는다`<br>`SettlementServiceTest.UAT_13_잘못_충당한_것을_취소하고_다시_충당하면_사유와_원래_기록이_남고_두_잔액이_맞는다` |
| `R05_08_PaidOnlyByAllocation` | `ReceivableLedgerTest.R05_08_상태만_완납으로_바꿀_방법이_없다`<br>`ReceivableLedgerTest.R05_08_충당액이_순확정액과_같고_0보다_클_때만_완납이다`<br>`ReceivableLedgerTest.R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다` |

## R06 변경 이력과 외부 전달. 거래마다 금액은 1원이다

| 액션 | 코드 |
|---|---|
| `AuditLater` | 구현 없음 (잘못된 설계에만 있음) |
| `Begin` | `OperationRunner.execute` |
| `Commit` | `OperationRunner.execute` |
| `Crash` | 구현 없음 (환경: 장애) |
| `Deliver` | `OutboxDispatcher.delivered` |
| `DeliverAckLost` | 구현 없음 (환경: 장애) |
| `DeliveryFails` | `OutboxDispatcher.failed` |
| `Operator` | `DeliveryDesk.handle` |
| `SendEarly` | 구현 없음 (잘못된 설계에만 있음) |
| `SendFromMemory` | 구현 없음 (잘못된 설계에만 있음) |
| `Toggle` | 구현 없음 (환경: 외부 시스템의 상태) |

| 변수 | 코드 |
|---|---|
| `outbox` | `Delivery.status` |
| `tries` | `Delivery.attempts` |

| 상수 | 코드 |
|---|---|
| `MaxTries` | `OutboxDispatcher.MAX_TRIES` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R06_03_SavedWithAudit` | `OperationRunnerTest.R06_03_변경_이력을_남기지_않은_거래는_저장하지_않는다`<br>`OperationRunnerTest.R06_03_저장하기_직전에_연결이_끊기면_아무것도_남지_않는다`<br>`OperationRunnerTest.R06_03_처리하다_실패하면_거래와_이력과_전달할_것이_모두_없고_같은_번호를_다시_쓸_수_있다` |
| `R06_04_EventuallyDelivered` | `DeliveryDeskTest.R06_04_담당자가_다시_보내게_하면_같은_이벤트_번호로_전달되고_횟수는_새로_센다`<br>`OutboxDispatcherTest.R06_04_저장된_결과를_저장된_순서대로_전달한다`<br>`OutboxDispatcherTest.R06_04_전달_직후_죽으면_임대가_끝난_뒤_같은_이벤트_번호로_다시_보낸다`<br>`OutboxDispatcherTest.R06_05_실패하면_사유를_남기고_정한_간격으로_다시_보낸다` |
| `R06_04_OnlySavedDelivered` | `OperationRunnerTest.R06_03_처리하다_실패하면_거래와_이력과_전달할_것이_모두_없고_같은_번호를_다시_쓸_수_있다`<br>`OutboxDispatcherTest.R06_04_저장되지_않은_결과는_전달하지_않는다` |
| `R06_05_FailureKeepsAmount` | `DeliveryDeskTest.R06_05_보내지_않고_끝내면_처리자와_사유가_남고_금액은_그대로다`<br>`OutboxDispatcherTest.R06_05_다섯_번_실패하면_담당자_목록에_오르고_금액은_그대로다` |
| `R06_05_StaysListed` | `DeliveryDeskTest.R06_05_보내지_않고_끝내면_처리자와_사유가_남고_금액은_그대로다`<br>`OutboxDispatcherTest.R06_05_다섯_번_실패하면_담당자_목록에_오르고_금액은_그대로다`<br>`OutboxDispatcherTest.R06_05_실패하면_사유를_남기고_정한_간격으로_다시_보낸다` |

## R07 감액, 상각, 환불, 강제 취소와 승인. 3원짜리 채권 하나와 그 고객의 수납금이다

| 액션 | 코드 |
|---|---|
| `Allocate` | `SettlementService.allocate` |
| `Approve` | `ApprovalService.approve` |
| `CancelReceipt` | `ReverseReceiptAction.execute` |
| `Chargeback` | `ForcedReturns.apply` |
| `Done` | `ApprovalService.execute` |
| `Receive` | `SettlementService.receive` |
| `RefundConfirmed` | `ManualRefunds.transferred`<br>`RefundProcessor.confirm` |
| `RefundRejected` | `ManualRefunds.failed`<br>`RefundProcessor.reject` |
| `RefundSucceedsLate` | `RefundProcessor.reserveAgain` |
| `RefundTimeout` | `RefundProcessor.markUnknown` |
| `RequestRefund` | `RefundAction.execute` |
| `ReverseCredit` | `ReverseCreditAction.execute` |
| `ReverseWriteOff` | `ReverseWriteOffAction.execute` |
| `RunCredit` | `CreditAction.execute` |
| `RunWriteOff` | `WriteOffAction.execute` |
| `Stale` | `ApprovalService.approve`<br>`ApprovalService.execute` |
| `Unallocate` | `SettlementService.reverse` |

| 변수 | 코드 |
|---|---|
| `cr` | `ReverseCreditAction.left` |
| `invoice` | `BillingRecords.invoicesOf` |
| `rf` | `Refund` |
| `wo` | `ExcessRelease.writeOffsLeft` |

| 불변식과 속성 | 테스트 |
|---|---|
| `BalanceNotNegative` | `CreditTest.R07_03_R07_06_상각을_먼저_되돌리고_모자라는_만큼만_충당을_푼다` |
| `R07_01_InvoiceUnchanged` | `AddChargeTest.R02_09_확정한_금액은_추가_청구_문서와_거래로만_늘고_원본은_그대로다`<br>`BillingCommandServiceTest.R07_01_R01_07_추가_청구와_차감과_취소를_해도_확정한_문서는_그대로다`<br>`BillingCommandServiceTest.R07_01_애플리케이션은_확정한_문서와_근거를_고칠_수_없다`<br>`ReverseCreditTest.R07_06_정정이_원래_감액을_가리키고_원본과_감액_문서는_그대로다` |
| `R07_03_ReleasedMoneyStays` | `CreditTest.R07_03_R07_06_상각을_먼저_되돌리고_모자라는_만큼만_충당을_푼다`<br>`CreditTest.R07_03_UAT_11_완납된_청구를_감액하면_풀린_돈이_미충당으로_남고_반환되지_않는다`<br>`CreditTest.R07_03_여러_수납이면_가장_최근_충당부터_푼다`<br>`InvoiceCorrectionTest.R07_03_재충당을_승인받으면_새_청구에_충당하고_남는_돈만_미충당이_된다`<br>`ReverseCreditTest.R07_03_정정해도_감액_때_풀린_충당은_되살아나지_않고_미수가_생긴다` |
| `R07_04_ReturnedNotAllocated` | `ForcedReturnTest.R07_04_강제로_반환된_금액은_충당에서_풀려_채권이_되살아나고_자동으로_결제하지_않는다`<br>`ForcedReturnTest.R07_04_미충당에서_먼저_빼고_모자란_만큼만_최근_충당부터_푼다`<br>`ForcedReturnTest.R07_08_묶인_환불과_겹쳐_받은_금액을_넘는_차지백은_반영하지_않고_차이_건으로_남긴다`<br>`ForcedReturnTest.R07_08_반영하지_못한_차지백은_승인받아야_반영되고_쓸_수_있는_금액과_충당액의_합을_넘으면_반영되지_않는다`<br>`ManualRefundTest.R07_04_같은_송금_거래번호를_다시_등록해도_한_번만_반영하고_다른_환불에는_쓸_수_없다`<br>`ManualRefundTest.R07_08_송금_환불은_결과를_등록하기_전까지_금액을_묶어_두고_자동으로_보내거나_확인하지_않는다`<br>`ManualRefundTest.R07_08_실패로_등록한_송금이_실제로_나갔으면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다`<br>`RefundConcurrencyTest.R07_04_같은_차지백이_동시에_여러_번_와도_채권은_한_번만_되살아난다`<br>`RefundConcurrencyTest.R07_04_환불_전송과_차지백이_겹쳐도_받은_금액을_넘게_돌려주지_않는다`<br>`RefundConcurrencyTest.R07_08_환불과_수납_취소를_동시에_실행해도_하나만_되고_받은_금액을_넘게_빠지지_않는다`<br>`RefundControllerTest.UAT_11_R07_04_완납된_청구를_감액하고_환불해도_채권은_한_번만_준다`<br>`RefundTest.R07_08_실패로_확정한_환불이_나중에_성공하면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다`<br>`ReverseReceiptTest.R07_04_수납을_취소하면_충당이_모두_풀려_채권이_되살아나고_원래_기록은_남으며_자동으로_결제하지_않는다`<br>`ReverseReceiptTest.R07_08_묶인_환불이나_돌려준_금액이_있는_수납과_카드_수납은_취소할_수_없다` |
| `R07_05_WriteOffApprovedWithinBalance` | `WriteOffTest.R07_05_미수잔액보다_많거나_0_이하면_요청할_수_없다`<br>`WriteOffTest.R07_05_승인된_금액만_상각하고_자동_회수를_중단한다`<br>`WriteOffTest.R07_05_승인한_뒤_입금되면_상각하지_않는다` |
| `R07_06_ReversalWithinOriginal` | `CreditTest.R07_03_R07_06_상각을_먼저_되돌리고_모자라는_만큼만_충당을_푼다`<br>`ReverseCreditTest.R07_06_같은_감액을_되돌리는_승인들을_동시에_실행해도_한도를_넘지_않는다`<br>`ReverseCreditTest.R07_06_나눠_되돌려도_누계는_원래_감액을_넘을_수_없다`<br>`ReverseCreditTest.R07_06_앞선_정정이_끝나기_전에_온_정정은_기다렸다가_실행되지_않는다`<br>`ReverseCreditTest.R07_06_정정이_원래_감액을_가리키고_원본과_감액_문서는_그대로다`<br>`WriteOffTest.R07_06_UAT_17_상각한_뒤_일부를_회수해도_상각_이력이_남고_정정이_원래_거래를_가리킨다`<br>`WriteOffTest.R07_06_같은_상각을_되돌리는_승인_둘은_하나만_실행된다`<br>`WriteOffTest.R07_06_정정액의_누계는_원래_상각을_넘을_수_없다` |
| `R07_07_ApprovalUsedOnceAsIs` | `AddChargeTest.R07_07_같은_금액을_보고_승인한_추가_청구들을_동시에_실행해도_하나만_반영된다`<br>`AddChargeTest.R07_07_승인_하나로_한_번만_반영된다`<br>`AddChargeTest.R07_07_승인한_뒤_금액이_바뀌면_실행되지_않는다`<br>`ApprovalServiceTest.R07_07_서로_다른_요청으로_동시에_실행해도_한_번만_실행된다`<br>`ApprovalServiceTest.R07_07_승인된_내용_그대로_실행하고_승인과_거래를_연결한다`<br>`ApprovalServiceTest.R07_07_승인한_뒤_금액이_바뀌면_실행하지_않고_다시_승인받게_한다`<br>`CreditTest.R07_07_승인한_뒤_금액이_바뀌면_실행되지_않는다`<br>`InvoiceCorrectionTest.R07_07_취소를_승인한_뒤_금액이_바뀌면_실행되지_않는다`<br>`ReverseCreditTest.R07_06_같은_감액을_되돌리는_승인들을_동시에_실행해도_한도를_넘지_않는다`<br>`ReverseCreditTest.R07_07_승인한_뒤_청구가_취소되고_재발행되면_금액이_같아도_실행되지_않는다`<br>`ReverseCreditTest.R07_07_채권의_금액이_같아도_되돌릴_감액이_이미_줄었으면_다시_승인받는다` |
| `R07_08_UnresolvedRefundReserved` | `ForcedReturnTest.R07_08_묶인_환불과_겹쳐_받은_금액을_넘는_차지백은_반영하지_않고_차이_건으로_남긴다`<br>`ForcedReturnTest.R07_08_반영하지_못한_차지백은_승인받아야_반영되고_쓸_수_있는_금액과_충당액의_합을_넘으면_반영되지_않는다`<br>`ForcedReturnTest.R07_08_차단만_풀면_금액은_그대로이고_처리하지_않은_차지백이_남아_있으면_환불이_계속_막힌다`<br>`ManualRefundTest.R07_08_송금_환불은_결과를_등록하기_전까지_금액을_묶어_두고_자동으로_보내거나_확인하지_않는다`<br>`ManualRefundTest.R07_08_송금하지_못했다고_등록하면_묶은_금액이_풀리고_다시_요청할_수_있다`<br>`ManualRefundTest.R07_08_실패로_등록한_송금이_실제로_나갔으면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다`<br>`RefundConcurrencyTest.R07_04_환불_전송과_차지백이_겹쳐도_받은_금액을_넘게_돌려주지_않는다`<br>`RefundConcurrencyTest.R07_08_같은_송금_결과와_실패를_동시에_등록해도_한_번만_반영한다`<br>`RefundConcurrencyTest.R07_08_같은_수납의_환불_승인_둘을_동시에_실행해도_하나만_금액을_묶는다`<br>`RefundConcurrencyTest.R07_08_결과를_확인하는_순간과_겹친_충당은_확정된_결과에_따라서만_성립한다`<br>`RefundConcurrencyTest.R07_08_늦게_깨어난_프로세스의_응답과_이어받은_프로세스의_응답이_겹쳐도_한_번만_환불한다`<br>`RefundConcurrencyTest.R07_08_앞선_충당이_끝나기를_기다린_환불은_다시_승인받아야_한다`<br>`RefundConcurrencyTest.R07_08_여러_프로세스가_같은_환불을_집어도_한_번만_보내고_한_번만_반영한다`<br>`RefundConcurrencyTest.R07_08_조회와_웹훅이_동시에_같은_결과를_알려도_한_번만_반영한다`<br>`RefundConcurrencyTest.R07_08_환불과_수납_취소를_동시에_실행해도_하나만_되고_받은_금액을_넘게_빠지지_않는다`<br>`RefundControllerTest.UAT_11_R07_04_완납된_청구를_감액하고_환불해도_채권은_한_번만_준다`<br>`RefundTest.R07_08_결과를_모르면_오래_지나도_묶어_두고_확인된_결과대로만_바꾼다`<br>`RefundTest.R07_08_보내기_직전이나_직후에_죽어도_금액을_묶어_두고_한_번만_환불한다`<br>`RefundTest.R07_08_실패로_확정한_환불이_나중에_성공하면_풀린_돈이_남아_있을_때만_반영하고_차이_건을_남긴다`<br>`RefundTest.R07_08_요청한_환불_금액은_보내기_전에도_충당과_다른_환불에_쓰이지_않는다`<br>`RefundTest.R07_08_확정_실패면_묶은_금액을_풀고_다시_요청할_수_있다`<br>`ReverseReceiptTest.R07_08_묶인_환불이나_돌려준_금액이_있는_수납과_카드_수납은_취소할_수_없다` |

## R08 채권 원장, 과거 잔액, 마감, 백업 복원

| 액션 | 코드 |
|---|---|
| `Charge` | `PaymentTransactions.startSending` |
| `Close` | `PeriodClosing.close` |
| `FixRow` | 구현 없음 (잘못된 설계에만 있음) |
| `Post` | `DatabaseReceivableLedger.post` |
| `Read` | 구현 없음 (잘못된 설계에만 있음) |
| `Reconcile` | `ExternalRequestSwitch.finishRecoveryCheck` |
| `RegisterLost` | `PaymentTransactions.registerLost` |
| `RestoreBackup` | 구현 없음 (환경: 장애) |
| `Tick` | 구현 없음 (환경: 시간) |
| `TurnOn` | `ExternalRequestSwitch.turnOn` |

| 변수 | 코드 |
|---|---|
| `auto` | `DatabaseExternalRequestGate.isOpen` |
| `bal` | `DatabaseReceivableQueries.get` |
| `closed` | `DatabasePostingCalendar.closedThrough` |
| `rows` | `DatabaseReceivableQueries.movements` |

| 불변식과 속성 | 테스트 |
|---|---|
| `NoDoubleCharge` | `LostPaymentTest.R08_06_시도까지_사라진_결제를_등록하고_다시_켜면_두_번_출금하지_않는다`<br>`ReconciliationCaseTest.수납이_없는_카드_결제_누락은_유형을_바꿔도_종료하거나_대조를_끝낼_수_없다` |
| `R08_01_BalanceEquation` | `ReceivableLedgerTest.R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다`<br>`ReceivableLedgerTest.R08_01_발생_10000원에서_3000원을_차감하고_5000원을_충당하면_잔액은_2000원이다`<br>`ReceivableLedgerTest.R08_01_여러_거래가_동시에_같은_채권을_바꿔도_기록의_합과_잔액이_같다` |
| `R08_02_AfterIsRunningSum` | `ReceivableLedgerTest.R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다`<br>`ReceivableLedgerTest.R08_02_모든_변동에_시점과_유형과_원본과_변동_후_잔액이_있다` |
| `R08_02_AppendOnly` | `ReceivableLedgerTest.R08_02_기록된_변동은_고치거나_지울_수_없고_정정해도_그대로다` |
| `R08_03_PastAnswerStable` | `OperationRunnerTest.R08_03_고객의_첫_거래가_진행_중이어도_끝날_때까지_기다린다`<br>`OperationRunnerTest.R08_03_여러_고객을_조회하기_전에_진행_중인_거래를_모두_기다린다`<br>`OperationRunnerTest.R08_03_자정을_넘겨_락을_기다린_거래의_저장_시각은_락을_잡은_뒤다`<br>`ReceivableLedgerTest.R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다`<br>`ReceivableLedgerTest.R08_03_진행_중인_거래가_있으면_끝난_뒤에_답해서_다시_물어도_같다`<br>`ReceivableLedgerTest.UAT_14_R08_03_지금_아는_그날의_잔액과_그날_알고_있던_잔액을_모두_조회한다`<br>`ReceivableReportTest.R08_03_한_번_답한_과거의_목록과_합계는_그_뒤의_거래로_바뀌지_않는다`<br>`ReportConcurrencyTest.R08_03_진행_중인_거래가_끝난_뒤에_답해_과거_합계가_바뀌지_않는다` |
| `R08_03_QueryIsSum` | `ReceivableLedgerTest.R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다`<br>`ReceivableLedgerTest.UAT_14_R08_03_지금_아는_그날의_잔액과_그날_알고_있던_잔액을_모두_조회한다` |
| `R08_04_ClosedPeriodFrozen` | `PeriodClosingTest.R08_04_마감된_날짜의_늦은_거래는_다음_열린_날짜에_넣고_발생일을_남긴다`<br>`PeriodClosingTest.R08_04_마감이_먼저_시작됐으면_거래가_기다렸다가_다음_열린_날짜에_들어간다`<br>`PeriodClosingTest.R08_04_여러_고객의_거래가_몰리는_중에_마감해도_마감된_날짜에_기록이_늘지_않는다`<br>`PeriodClosingTest.R08_04_진행_중인_거래가_있으면_끝날_때까지_마감이_기다린다`<br>`SettlementServiceTest.R08_04_충당할_날이_마감됐으면_양쪽_원장_모두_다음_열린_날짜에_넣는다` |
| `R08_05_CancelNotBeforeAllocation` | `ForcedReturnTest.R08_05_차지백이_충당보다_먼저_일어났어도_충당_취소는_원래_충당보다_앞서지_않는다` |
| `R08_05_NeverBelowZero` | `SettlementConcurrencyTest.R08_05_두_담당자가_같은_수납을_동시에_충당하면_받은_금액을_넘는_쪽은_거부된다`<br>`SettlementConcurrencyTest.R08_05_두_담당자가_같은_채권에_동시에_충당하면_잔액을_넘는_쪽은_거부된다`<br>`SettlementConcurrencyTest.R08_05_앞선_충당이_끝나기를_기다린_충당은_줄어든_잔액으로_다시_판단한다`<br>`SettlementServiceTest.R08_05_무작위로_수납하고_충당하고_취소해도_한도와_합이_맞는다`<br>`SettlementServiceTest.R08_05_채권의_잔액이나_수납의_쓸_수_있는_금액을_넘는_충당은_거부한다` |
| `R08_05_NoAllocationBeforeOrigin` | `SettlementServiceTest.R08_05_무작위로_청구하고_감액하고_충당해도_과거의_잔액이_0보다_작지_않다`<br>`SettlementServiceTest.R08_05_채권이_생기기_전에_들어온_입금을_충당해도_발생일_전의_잔액은_0원이다` |
| `R08_05_PastNeverBelowZero` | `SettlementServiceTest.R08_05_무작위로_청구하고_감액하고_충당해도_과거의_잔액이_0보다_작지_않다`<br>`SettlementServiceTest.R08_05_입금일의_잔액이_충분해도_그_뒤에_모자란_날이_있으면_그_다음에_귀속한다`<br>`SettlementServiceTest.R08_05_채권이_생기기_전에_들어온_입금을_충당해도_발생일_전의_잔액은_0원이다`<br>`SettlementServiceTest.R08_05_추가_청구_전에_들어온_입금을_충당해도_과거_어느_날의_잔액도_0보다_작아지지_않는다` |
| `R08_05_PastUnallocatedNeverBelowZero` | `ForcedReturnTest.R08_05_충당에_묶였던_때_일어난_차지백은_푼_날에_귀속하고_실제로_일어난_시각을_남긴다`<br>`SettlementServiceTest.R08_05_충당을_풀어_다른_채권에_충당하면_푼_날에_귀속해_과거의_미충당액이_0보다_작아지지_않는다` |
| `R08_06_CheckCanFinish` | `LostPaymentTest.R08_06_채권까지_사라진_결제는_새_채권을_지정하고_증빙을_남겨_등록한다` |
| `R08_06_NoSendBeforeCheck` | `LostPaymentTest.R08_06_시도까지_사라진_결제를_등록하고_다시_켜면_두_번_출금하지_않는다`<br>`RecoveryTest.R08_06_복원하면_대조를_끝내고_사람이_켤_때까지_결제와_환불_요청이_막힌다` |

## R09 카드 승인과 결제사 정산금 입금은 다른 거래다

| 액션 | 코드 |
|---|---|
| `BookDeposit` | `ExternalTransactionService.bookCustomerMoney` |
| `BookSettlement` | `ExternalTransactionService.bookSettlement` |
| `CardPays` | `PaymentTransactions.succeed` |
| `CustomerDeposits` | 구현 없음 (환경: 고객) |
| `PgSettles` | 구현 없음 (환경: 결제사) |

| 변수 | 코드 |
|---|---|
| `booked` | `ExternalTransactionService.find` |

| 불변식과 속성 | 테스트 |
|---|---|
| `R09_04_SettlementIsNotCustomerMoney` | `ExternalTransactionTest.UAT_16_R09_04_정산금과_수수료는_수납액과_미수잔액을_바꾸지_않는다` |

## 테스트로만 확인하는 규칙

화면, 조회, 산식처럼 명세에서 뺀 규칙이다.

| 규칙 | 테스트 |
|---|---|
| R01-03 | `SubscriptionServiceTest.R01_03_구독마다_가입일과_요금제와_주기와_기준일과_할인과_상태가_있다` |
| R01-08 | `ChangeServiceTest.R01_08_적용된_변경마다_전후_조건과_적용일과_처리일과_처리자와_사유가_남는다` |
| R02-01 | `BillingControllerTest.R02_01_다섯_날짜를_따로_보이고_실제_납부일은_수납이_있을_때만_있다` |
| R02-04 | `StandardCycleCalculatorTest.R02_04_UAT_04_30일_중_15일_남았을_때_올리면_차액은_2500원이다`<br>`StandardCycleCalculatorTest.R02_04_기준일을_15일로_바꾸면_보정_회차_15일을_28일로_나눈다`<br>`StandardCycleCalculatorTest.R02_04_일할_금액은_순요금에_남은_일수를_곱하고_그_달의_일수로_나눠_반올림한다` |
| R02-06 | `StandardCycleCalculatorTest.R02_06_UAT_05_정률_다음에_정액을_뺀다`<br>`StandardCycleCalculatorTest.R02_06_같은_입력이면_금액과_항목과_근거가_같다` |
| R02-08 | `BillingControllerTest.R02_08_예정액과_확정액과_산정_근거를_나눠_보인다`<br>`StandardCycleCalculatorTest.R02_07_R02_08_무작위_할인에서도_0원_이상이고_항목의_합이_금액이다` |
| R04-03 | `PaymentApiTest.R04_03_담당자는_예정일과_시도별_결과와_남은_금액을_저장된_값_그대로_본다` |
| R05-02 | `ReceiptControllerTest.R05_02_수납의_근거를_보여_주고_입금자를_모르면_모른다고_표시한다`<br>`ReceiptLedgerTest.R05_02_입금일과_거래_식별_정보와_금액과_수단을_남기고_모르는_입금자는_비워_둔다` |
| R06-01 | `BillingSummaryTest.R06_01_0원_회차는_완납이_아니라_청구액_없음이다`<br>`BillingSummaryTest.R06_01_구독과_청구와_채권과_결제와_수납과_충당의_상태를_따로_보인다`<br>`BillingSummaryTest.R06_01_청구가_취소된_회차는_취소로_보인다` |
| R06-02 | `BillingSummaryTest.R06_02_모든_회차의_예정액과_확정액과_회수액과_미수잔액이_원장에서_계산한_값과_같다` |
| R06-06 | `CustomerNotificationTest.R06_06_두_프로세스가_모두_보냈으면_기록은_하나다`<br>`CustomerNotificationTest.R06_06_보내지_못한_안내는_보낸_것으로_남지_않는다`<br>`CustomerNotificationTest.R06_06_보낸_안내마다_내용과_시점이_남는다`<br>`CustomerNotificationTest.R06_06_보낸_직후_죽어도_다시_보낸_뒤_한_번_기록된다` |
| R07-02 | `InvoiceCorrectionTest.R07_02_취소하면_원본과_취소_금액과_사유가_연결되고_채권은_남지_않는다` |
| R09-01 | `ExternalTransactionTest.R09_01_R09_02_수납에_없는_거래는_누락이고_금액을_고치거나_수납을_만들지_않는다`<br>`ExternalTransactionTest.R09_01_수납과_같은_결제와_입금은_일치하고_차이_건이_없다`<br>`ExternalTransactionTest.R09_01_환불과_차지백은_내부의_반환_기록과_비교한다` |
| R09-02 | `ExternalTransactionTest.R09_01_R09_02_수납에_없는_거래는_누락이고_금액을_고치거나_수납을_만들지_않는다`<br>`ExternalTransactionTest.R09_02_정산금이_고객의_입금으로_기록돼_있으면_중복으로_알린다`<br>`ExternalTransactionTest.R09_02_한_거래에_여러_유형의_차이가_있으면_모두_적는다`<br>`ExternalTransactionTest.R09_02_환불과_차지백의_누락과_금액_차이를_찾는다`<br>`ReconciliationCaseTest.R09_02_유형이_없는_차이는_만들거나_남길_수_없고_조사하며_바꿀_수_있다` |
| R09-03 | `ReconciliationCaseTest.R09_03_담당자와_원인과_조치가_있어야_종료하고_조사_과정이_모두_남는다` |
| R09-05 | 다음 출시 |
| R10-01 | `ReceivableReportTest.R10_01_목록의_상태와_연체는_채권의_판단과_같다`<br>`ReceivableReportTest.R10_01_조건마다_맞는_채권이_모두_있고_맞지_않는_채권은_없다`<br>`ReceivableReportTest.R10_01_쪽을_넘겨도_빠지거나_겹치지_않고_합계는_조건_전체의_합이다` |
| R10-02 | `ReceivableReportTest.R10_02_회수액과_상각액과_미충당_수납금을_섞지_않는다` |
| R10-03 | 다음 출시 |
| R10-04 | 다음 출시 |
| R10-05 | 다음 출시 |
