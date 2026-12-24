------------------------- MODULE R08_LedgerBalance -------------------------
(* R08: 채권 원장, 과거 잔액, 마감, 백업 복원.
   Part = "ledger":  3원짜리 채권과 4원짜리 수납금. 거래마다 한 번씩 일어날 수 있다
   Part = "restore": DB를 과거 백업으로 되돌린 뒤의 자동결제
   채권은 2일에 생기고 돈은 1일에 들어왔을 수 있다.
   복원하면 백업 뒤의 기록이 사라지므로 R08-02, R08-04는 복원이 없을 때만 성립한다. *)
EXTENDS Integers, Sequences, FiniteSets
CONSTANTS Part, Ops, MaxDay,
  Design  \* "safe"
          \* "lostupdate":   읽어 둔 잔액에서 계산한 값으로 덮어쓴다
          \* "stalecheck":   한도를 읽어 둔 값으로 확인한다
          \* "fixrow":       잘못 적은 변동 기록을 고친다
          \* "lastbalance":  과거 잔액을 마지막 기록의 변동 후 잔액으로 구한다
          \* "postoriginal": 늦게 확인된 거래를 마감된 날짜에 넣는다
          \* "beforeorigin": 충당을 채권이 생기기 전인 입금일에 넣는다
          \* "originonly":   충당의 귀속일을 정할 때 추가 청구일은 보지 않는다
          \* "cashignored":  충당의 귀속일을 정할 때 채권만 보고 수납의 미충당액은 보지 않는다
          \* "cancelbefore": 충당 취소를 원래 충당보다 앞선 날에 넣는다
          \* "oldkeyonly":   채권이 새로 만들어졌으면 사라진 결제를 등록하지 않는다
          \* "unregistered": 사라진 결제를 수납으로 등록하지 않고 대조를 끝낸다
          \* "autoresume":   복원한 뒤 자동결제가 바로 다시 돈다

VARIABLES day, closed, rows, bal, used, seen, done,
          pgPaid, dbPaid, auto, unchecked, sentUnchecked,
          reborn  \* 복원으로 채권까지 사라져 새 번호로 다시 만들었다
ledgerVars == <<day, closed, rows, bal, used, seen, done>>
restoreVars == <<pgPaid, dbPaid, auto, unchecked, sentUnchecked, reborn>>
vars == <<ledgerVars, restoreVars>>

\* 거래 유형별 채권 증감과 수납금 사용액
Delta == [add |-> 1, credit |-> -1, alloc1 |-> -2, alloc2 |-> -2, writeoff |-> -1, return |-> 0, back1 |-> 2, other |-> 0]
Uses  == [origin |-> 0, add |-> 0, credit |-> 0, alloc1 |-> 2, alloc2 |-> 2, writeoff |-> 0, return |-> 3, back1 |-> -2, other |-> 3]
Got == 4
OriginDay == 2
Allocs == {"alloc1", "alloc2"}  \* back1은 alloc1의 취소, other는 1일부터 있던 다른 채권에 하는 충당이다
Max(a, b) == IF a > b THEN a ELSE b
Idx == 1..Len(rows)
RECURSIVE Used(_)
Used(S) == IF S = {} THEN 0 ELSE LET k == CHOOSE x \in S : TRUE IN Uses[rows[k].type] + Used(S \ {k})
RECURSIVE Sum(_)
Sum(S) == IF S = {} THEN 0 ELSE LET k == CHOOSE x \in S : TRUE IN rows[k].amt + Sum(S \ {k})

TypeOK == /\ day \in 1..MaxDay /\ closed \in 0..MaxDay /\ Len(rows) <= Cardinality(Ops) + 1
          /\ bal \in Int /\ used \in Nat /\ done \subseteq Ops

Init ==
  /\ day = OriginDay /\ closed = 0 /\ bal = 3 /\ used = 0 /\ done = {}
  /\ rows = <<[type |-> "origin", amt |-> 3, post |-> OriginDay, rec |-> OriginDay, after |-> 3]>>
  /\ seen = [o \in Ops |-> <<-1, -1>>]
  /\ pgPaid = 0 /\ dbPaid = FALSE /\ auto = TRUE /\ unchecked = FALSE /\ sentUnchecked = FALSE /\ reborn = FALSE

Tick == day < MaxDay /\ day' = day + 1 /\ UNCHANGED <<closed, rows, bal, used, seen, done>>
Close == closed + 1 < day /\ closed' = closed + 1 /\ UNCHANGED <<day, rows, bal, used, seen, done>>
Racy == Design \in {"lostupdate", "stalecheck"}
Read(o) == /\ Racy /\ o \notin done /\ seen[o] = <<-1, -1>>
           /\ seen' = [seen EXCEPT ![o] = <<bal, used>>] /\ UNCHANGED <<day, closed, rows, bal, used, done>>
\* occ는 외부에서 실제로 일어난 날이다. 마감됐으면 다음 열린 날짜에 넣는다.
\* 충당은 입금일부터, 그 뒤 어느 날의 잔액도 0보다 작아지지 않는 가장 이른 날에 넣는다(Q50, Q53).
\* 잔액은 채권의 미수와 수납의 미충당액을 모두 본다(Q54). 충당 취소는 원래 충당보다 앞설 수 없다(Q55). 채권의 청구액을 고치는 거래는 처리한 날에 넣는다
AsOf(a) == Sum({k \in Idx : rows[k].post <= a})
CashAsOf(a) == Got - Used({k \in Idx : rows[k].post <= a})
PostOf(o) == LET k == CHOOSE x \in Idx : rows[x].type = o IN rows[k].post
AllocDay(o, from) ==
  LET ok == {d \in from..day : \A a \in d..day : /\ AsOf(a) + Delta[o] >= 0
                                            /\ (CashAsOf(a) >= Uses[o] \/ Design = "cashignored")}
  IN IF ok = {} THEN day ELSE CHOOSE d \in ok : \A e \in ok : d <= e
Post(o, occ) ==
  /\ o \notin done /\ occ <= day /\ (o \in Allocs \cup {"return", "back1", "other"} \/ occ = day) /\ (Racy => seen[o] # <<-1, -1>>)
  /\ o = "back1" => "alloc1" \in done
  /\ LET b == IF Design = "stalecheck" THEN seen[o][1] ELSE Sum(Idx)
         u == IF Design = "stalecheck" THEN seen[o][2] ELSE used
         due == IF o = "back1" /\ Design # "cancelbefore" THEN Max(occ, PostOf("alloc1"))
                ELSE IF o \notin Allocs \cup {"other"} \/ Design = "beforeorigin" THEN occ
                ELSE IF Design = "originonly" THEN Max(occ, OriginDay)
                ELSE AllocDay(o, occ)
         post == IF due > closed \/ Design = "postoriginal" THEN due ELSE closed + 1
     IN /\ b + Delta[o] >= 0 /\ u + Uses[o] <= Got
        /\ rows' = Append(rows, [type |-> o, amt |-> Delta[o], post |-> post, rec |-> day,
                                 after |-> Sum(Idx) + Delta[o]])
        /\ bal' = (IF Design = "lostupdate" THEN seen[o][1] ELSE bal) + Delta[o]
  /\ used' = used + Uses[o] /\ done' = done \cup {o} /\ UNCHANGED <<day, closed, seen>>
FixRow(k) == /\ Design = "fixrow" /\ k > 1 /\ rows[k].amt = -2
             /\ rows' = [rows EXCEPT ![k].amt = -1] /\ UNCHANGED <<day, closed, bal, used, seen, done>>
LedgerNext == /\ Part = "ledger" /\ UNCHANGED restoreVars
              /\ \/ Tick \/ Close
                 \/ \E o \in Ops : Read(o) \/ \E occ \in 1..MaxDay : Post(o, occ)
                 \/ \E k \in Idx : FixRow(k)

\* 자동결제가 출금을 요청하고 저장한다
Charge == /\ auto /\ ~dbPaid /\ pgPaid < 3 /\ pgPaid' = pgPaid + 1 /\ dbPaid' = TRUE
          /\ sentUnchecked' = (sentUnchecked \/ unchecked) /\ UNCHANGED <<auto, unchecked, reborn>>
RestoreBackup == /\ dbPaid' = FALSE /\ unchecked' = TRUE
                 /\ reborn' \in BOOLEAN
                 /\ auto' = (Design = "autoresume" /\ auto) /\ UNCHANGED <<pgPaid, sentUnchecked>>
\* 재무 담당자가 결제사에서 확인한 결제를 수납으로 등록한다. 등록하기 전에는 대조를 끝낼 수 없다(Q48).
\* 채권까지 사라졌으면 새로 만든 채권을 지정하고 증빙을 남겨 등록한다(Q56)
RegisterLost == /\ unchecked /\ pgPaid > 0 /\ ~dbPaid /\ (~reborn \/ Design # "oldkeyonly") /\ dbPaid' = TRUE
                /\ UNCHANGED <<pgPaid, auto, unchecked, sentUnchecked, reborn>>
Reconcile == /\ unchecked /\ (dbPaid = (pgPaid > 0) \/ Design = "unregistered") /\ unchecked' = FALSE
             /\ UNCHANGED <<pgPaid, dbPaid, auto, sentUnchecked, reborn>>
TurnOn == /\ ~auto /\ ~unchecked /\ auto' = TRUE /\ UNCHANGED <<pgPaid, dbPaid, unchecked, sentUnchecked, reborn>>
RestoreNext == /\ Part = "restore" /\ UNCHANGED ledgerVars
               /\ (Charge \/ RestoreBackup \/ RegisterLost \/ Reconcile \/ TurnOn)

Next == LedgerNext \/ RestoreNext
Spec == Init /\ [][Next]_vars

Of(types) == Sum({k \in Idx : rows[k].type \in types})
R08_01_BalanceEquation ==
  bal = Of({"origin"}) + Of({"add"}) + Of({"credit"}) + Of({"alloc1", "alloc2", "back1"}) + Of({"writeoff"})
R08_02_AfterIsRunningSum == \A k \in Idx : rows[k].after = Sum(1..k)
R08_02_AppendOnly == [][Len(rows') >= Len(rows) /\ \A k \in Idx : rows'[k] = rows[k]]_vars

In(a, k) == {i \in Idx : rows[i].post <= a /\ rows[i].rec <= k}
\* a 기준일의 잔액을 k일까지 알려진 기록으로 구한다
Query(a, k) == IF Design # "lastbalance" THEN Sum(In(a, k))
               ELSE IF In(a, k) = {} THEN 0
               ELSE rows[CHOOSE i \in In(a, k) : \A j \in In(a, k) : j <= i].after
R08_03_QueryIsSum == \A a, k \in 1..MaxDay : Query(a, k) = Sum(In(a, k))
\* 지난날까지 알던 것으로 조회하면 언제 조회해도 답이 같다
R08_03_PastAnswerStable == [][\A a, k \in 1..MaxDay : k < day => Query(a, k)' = Query(a, k)]_vars
R08_04_ClosedPeriodFrozen ==
  [][\A a \in 1..MaxDay : a <= closed =>
       {i \in 1..Len(rows') : rows'[i].post = a} = {i \in Idx : rows[i].post = a}]_vars
R08_05_NoAllocationBeforeOrigin == \A k \in Idx : rows[k].type \in Allocs => rows[k].post >= OriginDay
R08_05_PastNeverBelowZero == \A a \in 1..MaxDay : AsOf(a) >= 0
\* 충당한 기록이 들어간 날부터는 채권의 미수도 수납의 미충당액도 0보다 작지 않다
R08_05_AllocationKeepsPast ==
  [][LET n == Len(rows') IN n > Len(rows) /\ rows'[n].type \in Allocs \cup {"other"} =>
       \A a \in rows'[n].post..MaxDay : AsOf(a)' >= 0 /\ CashAsOf(a)' >= 0]_vars
R08_05_CancelNotBeforeAllocation == "back1" \in done => PostOf("back1") >= PostOf("alloc1")
R08_05_NeverBelowZero == Sum(Idx) >= 0 /\ used <= Got
R08_06_NoSendBeforeCheck == ~sentUnchecked
NoDoubleCharge == pgPaid <= 1
\* 대조를 끝내지 못해 결제와 환불이 계속 막히는 일이 없다
R08_06_CheckCanFinish == unchecked => ENABLED (RegisterLost \/ Reconcile)

\* 도달 확인: 마감 뒤 확인된 거래가 다음 열린 날짜에 들어가 두 잔액이 달라진다
NeverLatePosting == ~\E a, k \in 1..MaxDay : a <= k /\ k < day /\ closed > 0 /\ Query(a, k) # Query(a, day)
=============================================================================
