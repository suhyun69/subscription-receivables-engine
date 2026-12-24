--------------------------- MODULE R09_Settlement ---------------------------
(* R09: 카드 승인과 결제사 정산금 입금은 다른 거래다.
   고객은 카드로 3원, 계좌로 2원을 낼 수 있고, 결제사는 수수료 1원을 떼고 2원을 입금한다.
   채권은 6원이다. 외부 자료와의 비교(R09-01~03)는 테스트로 확인한다. *)
EXTENDS Integers, FiniteSets
CONSTANTS
  Design  \* "safe"
          \* "netreceipt":  카드 수납을 정산받은 금액으로 고친다
          \* "asdeposit":   정산금 입금을 고객의 계좌입금으로 기록한다

VARIABLES card, settled, deposit,   \* 외부에서 일어난 일
          booked,                   \* 은행 입금 중 처리한 것
          received, balance,        \* 고객의 수납액과 미수잔액
          fee
vars == <<card, settled, deposit, booked, received, balance, fee>>

TypeOK == /\ card \in BOOLEAN /\ settled \in BOOLEAN /\ deposit \in BOOLEAN
          /\ booked \subseteq {"settlement", "deposit"} /\ received \in 0..9 /\ balance \in -3..6 /\ fee \in 0..1
Init == /\ card = FALSE /\ settled = FALSE /\ deposit = FALSE /\ booked = {}
        /\ received = 0 /\ balance = 6 /\ fee = 0

CardPays == /\ ~card /\ card' = TRUE /\ received' = received + 3 /\ balance' = balance - 3
            /\ UNCHANGED <<settled, deposit, booked, fee>>
PgSettles == card /\ ~settled /\ settled' = TRUE /\ UNCHANGED <<card, deposit, booked, received, balance, fee>>
CustomerDeposits == ~deposit /\ deposit' = TRUE /\ UNCHANGED <<card, settled, booked, received, balance, fee>>
\* 2원짜리 입금 두 종류를 은행 내역에서 읽는다
BookSettlement ==
  /\ settled /\ "settlement" \notin booked /\ booked' = booked \cup {"settlement"} /\ fee' = 1
  /\ LET d == CASE Design = "netreceipt" -> -1 [] Design = "asdeposit" -> 2 [] OTHER -> 0
     IN received' = received + d /\ balance' = balance - d
  /\ UNCHANGED <<card, settled, deposit>>
BookDeposit ==
  /\ deposit /\ "deposit" \notin booked /\ booked' = booked \cup {"deposit"}
  /\ received' = received + 2 /\ balance' = balance - 2
  /\ UNCHANGED <<card, settled, deposit, fee>>

Next == CardPays \/ PgSettles \/ CustomerDeposits \/ BookSettlement \/ BookDeposit
Spec == Init /\ [][Next]_vars

CustomerPaid == (IF card THEN 3 ELSE 0) + (IF "deposit" \in booked THEN 2 ELSE 0)
R09_04_SettlementIsNotCustomerMoney == received = CustomerPaid /\ balance = 6 - CustomerPaid

\* 도달 확인: 정산금과 계좌입금이 모두 처리된다
NeverBothBooked == booked # {"settlement", "deposit"}
=============================================================================
