------------------------- MODULE R08_LedgerBalance -------------------------
(* R08: 채권 원장, 과거 잔액, 마감, 백업 복원.
   Part = "ledger":  3원짜리 채권과 4원짜리 수납금. 거래마다 한 번씩 일어날 수 있다
   Part = "restore": DB를 과거 백업으로 되돌린 뒤의 자동결제
   복원하면 백업 뒤의 기록이 사라지므로 R08-02, R08-04는 복원이 없을 때만 성립한다. *)
EXTENDS Integers, Sequences, FiniteSets
CONSTANTS Part, Ops, MaxDay,
  Design  \* "safe"
          \* "lostupdate":   읽어 둔 잔액에서 계산한 값으로 덮어쓴다
          \* "stalecheck":   한도를 읽어 둔 값으로 확인한다
          \* "fixrow":       잘못 적은 변동 기록을 고친다
          \* "lastbalance":  과거 잔액을 마지막 기록의 변동 후 잔액으로 구한다
          \* "postoriginal": 늦게 확인된 거래를 마감된 날짜에 넣는다
          \* "autoresume":   복원한 뒤 자동결제가 바로 다시 돈다

VARIABLES day, closed, rows, bal, used, seen, done,
          pgPaid, dbPaid, auto, unchecked, sentUnchecked
ledgerVars == <<day, closed, rows, bal, used, seen, done>>
restoreVars == <<pgPaid, dbPaid, auto, unchecked, sentUnchecked>>
vars == <<ledgerVars, restoreVars>>

\* 거래 유형별 채권 증감과 수납금 사용액
Delta == [add |-> 1, credit |-> -1, alloc1 |-> -2, alloc2 |-> -2, writeoff |-> -1, return |-> 0]
Uses  == [add |-> 0, credit |-> 0, alloc1 |-> 2, alloc2 |-> 2, writeoff |-> 0, return |-> 3]
Got == 4
Idx == 1..Len(rows)
RECURSIVE Sum(_)
Sum(S) == IF S = {} THEN 0 ELSE LET k == CHOOSE x \in S : TRUE IN rows[k].amt + Sum(S \ {k})

TypeOK == /\ day \in 1..MaxDay /\ closed \in 0..MaxDay /\ Len(rows) <= Cardinality(Ops) + 1
          /\ bal \in Int /\ used \in Nat /\ done \subseteq Ops

Init ==
  /\ day = 1 /\ closed = 0 /\ bal = 3 /\ used = 0 /\ done = {}
  /\ rows = <<[type |-> "origin", amt |-> 3, post |-> 1, rec |-> 1, after |-> 3]>>
  /\ seen = [o \in Ops |-> <<-1, -1>>]
  /\ pgPaid = 0 /\ dbPaid = FALSE /\ auto = TRUE /\ unchecked = FALSE /\ sentUnchecked = FALSE

Tick == day < MaxDay /\ day' = day + 1 /\ UNCHANGED <<closed, rows, bal, used, seen, done>>
Close == closed + 1 < day /\ closed' = closed + 1 /\ UNCHANGED <<day, rows, bal, used, seen, done>>
Racy == Design \in {"lostupdate", "stalecheck"}
Read(o) == /\ Racy /\ o \notin done /\ seen[o] = <<-1, -1>>
           /\ seen' = [seen EXCEPT ![o] = <<bal, used>>] /\ UNCHANGED <<day, closed, rows, bal, used, done>>
\* occ는 외부에서 실제로 일어난 날이다. 마감됐으면 다음 열린 날짜에 넣는다
Post(o, occ) ==
  /\ o \notin done /\ occ <= day /\ (Racy => seen[o] # <<-1, -1>>)
  /\ LET b == IF Design = "stalecheck" THEN seen[o][1] ELSE Sum(Idx)
         u == IF Design = "stalecheck" THEN seen[o][2] ELSE used
         post == IF occ > closed \/ Design = "postoriginal" THEN occ ELSE closed + 1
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
          /\ sentUnchecked' = (sentUnchecked \/ unchecked) /\ UNCHANGED <<auto, unchecked>>
RestoreBackup == /\ dbPaid' = FALSE /\ unchecked' = TRUE
                 /\ auto' = (Design = "autoresume" /\ auto) /\ UNCHANGED <<pgPaid, sentUnchecked>>
Reconcile == /\ unchecked /\ dbPaid' = (pgPaid > 0) /\ unchecked' = FALSE /\ UNCHANGED <<pgPaid, auto, sentUnchecked>>
TurnOn == /\ ~auto /\ ~unchecked /\ auto' = TRUE /\ UNCHANGED <<pgPaid, dbPaid, unchecked, sentUnchecked>>
RestoreNext == /\ Part = "restore" /\ UNCHANGED ledgerVars
               /\ (Charge \/ RestoreBackup \/ Reconcile \/ TurnOn)

Next == LedgerNext \/ RestoreNext
Spec == Init /\ [][Next]_vars

Of(types) == Sum({k \in Idx : rows[k].type \in types})
R08_01_BalanceEquation ==
  bal = Of({"origin"}) + Of({"add"}) + Of({"credit"}) + Of({"alloc1", "alloc2"}) + Of({"writeoff"})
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
R08_05_NeverBelowZero == Sum(Idx) >= 0 /\ used <= Got
R08_06_NoSendBeforeCheck == ~sentUnchecked
NoDoubleCharge == pgPaid <= 1

\* 도달 확인: 마감 뒤 확인된 거래가 다음 열린 날짜에 들어가 두 잔액이 달라진다
NeverLatePosting == ~\E a, k \in 1..MaxDay : a <= k /\ k < day /\ closed > 0 /\ Query(a, k) # Query(a, day)
=============================================================================
