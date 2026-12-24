----------------------- MODULE R05_ReceiptAllocation -----------------------
(* R05: 수납의 기록과 충당.
   수납 r1은 3원이고 고객을 안다. r2는 2원이고 처음에는 고객을 모른다.
   채권 a와 b는 2원, z는 0원이다. *)
EXTENDS Integers, Sequences, FiniteSets
CONSTANTS Ops, MaxRows,
  Design  \* "safe"
          \* "noevidence":   입금이 확인되기 전에 수납을 기록한다
          \* "noreason":     사유 없이 충당할 수 있다
          \* "splitsave":    충당 내역과 채권의 충당액을 따로 저장한다
          \* "staleread":    두 담당자가 먼저 읽은 미충당 금액으로 충당한다
          \* "autoguess":    금액이 같으면 고객을 모르는 수납도 충당한다
          \* "doublecancel": 이미 취소한 금액을 빼지 않고 다시 취소한다
          \* "deleterow":    충당 취소 때 원래 기록을 지운다
          \* "setpaid":      운영자가 완납으로 바꿀 수 있다
          \* "zeroispaid":   잔액이 0이면 완납으로 본다

VARIABLES confirmed, recorded, cust, rows, applied, pending, seen, flag
vars == <<confirmed, recorded, cust, rows, applied, pending, seen, flag>>

Rs == {"r1", "r2"}
Is == {"a", "b", "z"}
Got == [r1 |-> 3, r2 |-> 2]
Net == [a |-> 2, b |-> 2, z |-> 0]
Idx == 1..Len(rows)

RECURSIVE Add(_)
Add(S) == IF S = {} THEN 0 ELSE LET k == CHOOSE x \in S : TRUE IN rows[k].amt + Add(S \ {k})
OnInv(i) == Add({k \in Idx : rows[k].i = i})
OnRcp(r) == Add({k \in Idx : rows[k].r = r})
Cancelled(k) == -Add({j \in Idx : rows[j].orig = k})

TypeOK == /\ confirmed \subseteq Rs /\ recorded \subseteq Rs /\ Len(rows) <= MaxRows
          /\ cust \in [Rs -> {"?", "c1"}] /\ pending \in [Is -> Int] /\ flag \subseteq Is

Init == /\ confirmed = {} /\ recorded = {} /\ cust = [r1 |-> "c1", r2 |-> "?"]
        /\ rows = <<>> /\ applied = [i \in Is |-> 0] /\ pending = [i \in Is |-> 0]
        /\ seen = [o \in Ops |-> -1] /\ flag = {}

BankConfirms(r) == r \notin confirmed /\ confirmed' = confirmed \cup {r}
  /\ UNCHANGED <<recorded, cust, rows, applied, pending, seen, flag>>
RecordReceipt(r) ==
  /\ r \notin recorded /\ (r \in confirmed \/ Design = "noevidence")
  /\ recorded' = recorded \cup {r} /\ UNCHANGED <<confirmed, cust, rows, applied, pending, seen, flag>>
Identify(r) == cust[r] = "?" /\ cust' = [cust EXCEPT ![r] = "c1"]
  /\ UNCHANGED <<confirmed, recorded, rows, applied, pending, seen, flag>>

\* "staleread"만 쓴다: 담당자가 r1의 미충당 금액을 화면에서 읽어 둔다
Read(o) == /\ Design = "staleread" /\ seen[o] = -1 /\ "r1" \in recorded
           /\ seen' = [seen EXCEPT ![o] = Got["r1"] - OnRcp("r1")]
           /\ UNCHANGED <<confirmed, recorded, cust, rows, applied, pending, flag>>
Free(o, r) == IF Design = "staleread" THEN (IF r = "r1" THEN seen[o] ELSE 0) ELSE Got[r] - OnRcp(r)

Save(row) ==
  /\ rows' = Append(rows, row)
  /\ IF Design = "splitsave" THEN pending' = [pending EXCEPT ![row.i] = @ + row.amt] /\ UNCHANGED applied
                             ELSE applied' = [applied EXCEPT ![row.i] = @ + row.amt] /\ UNCHANGED pending
Allocate(o, r, i, x, why) ==
  /\ Len(rows) < MaxRows /\ r \in recorded
  /\ cust[r] = "c1" \/ (Design = "autoguess" /\ x = Got[r])
  /\ why # "" \/ Design = "noreason"
  /\ x <= Free(o, r) /\ x <= Net[i] - OnInv(i)
  /\ Save([r |-> r, i |-> i, amt |-> x, orig |-> 0, by |-> o, why |-> why, cust |-> cust[r]])
  /\ seen' = IF Design = "staleread" THEN [seen EXCEPT ![o] = -1] ELSE seen  \* 충당하면 화면을 다시 읽는다
  /\ UNCHANGED <<confirmed, recorded, cust, flag>>
Cancel(o, k, x) ==
  /\ Len(rows) < MaxRows /\ rows[k].orig = 0
  /\ x <= rows[k].amt - (IF Design = "doublecancel" THEN 0 ELSE Cancelled(k))
  /\ IF Design = "deleterow"
     THEN /\ x = rows[k].amt
          /\ rows' = SubSeq(rows, 1, k - 1) \o SubSeq(rows, k + 1, Len(rows))
          /\ applied' = [applied EXCEPT ![rows[k].i] = @ - x] /\ UNCHANGED pending
     ELSE Save([rows[k] EXCEPT !.amt = -x, !.orig = k, !.by = o])
  /\ UNCHANGED <<confirmed, recorded, cust, seen, flag>>
SaveApplied(i) ==
  /\ pending[i] # 0 /\ applied' = [applied EXCEPT ![i] = @ + pending[i]]
  /\ pending' = [pending EXCEPT ![i] = 0] /\ UNCHANGED <<confirmed, recorded, cust, rows, seen, flag>>
MarkPaid(i) == Design = "setpaid" /\ i \notin flag /\ flag' = flag \cup {i}
  /\ UNCHANGED <<confirmed, recorded, cust, rows, applied, pending, seen>>

Next ==
  \/ \E r \in Rs : BankConfirms(r) \/ RecordReceipt(r) \/ Identify(r)
  \/ \E i \in Is : SaveApplied(i) \/ MarkPaid(i)
  \/ \E o \in Ops : \/ Read(o)
                    \/ \E r \in Rs, i \in Is, x \in 1..2, why \in {"", "reason"} : Allocate(o, r, i, x, why)
                    \/ \E k \in Idx, x \in 1..2 : Cancel(o, k, x)
Spec == Init /\ [][Next]_vars

R05_01_ReceiptHasEvidence == recorded \subseteq confirmed
R05_03_AllocationComplete ==
  \A k \in Idx : rows[k].orig = 0 =>
    rows[k].r \in confirmed /\ rows[k].i \in Is /\ rows[k].by \in Ops /\ rows[k].why # ""
R05_04_AppliedIsSumOfReceipts == \A i \in Is : applied[i] = OnInv(i)
R05_05_WithinReceipt == \A r \in Rs : OnRcp(r) <= Got[r]
R05_06_CustomerKnown == \A k \in Idx : rows[k].cust = "c1"
R05_07_CancelWithinOriginal ==
  \A k \in Idx : rows[k].orig = 0 => Cancelled(k) <= rows[k].amt
R05_07_RowsKept == [][Len(rows') >= Len(rows) /\ \A k \in Idx : rows'[k] = rows[k]]_vars
Paid(i) == \/ i \in flag
           \/ Design = "zeroispaid" /\ Net[i] - OnInv(i) = 0
           \/ OnInv(i) = Net[i] /\ OnInv(i) > 0
R05_08_PaidOnlyByAllocation == \A i \in Is : Paid(i) <=> (OnInv(i) = Net[i] /\ OnInv(i) > 0)

\* 도달 확인: 한 채권을 두 수납으로 나눠 완납한다
NeverPaidByTwo == ~\E i \in Is, j, k \in Idx :
  Paid(i) /\ rows[j].i = i /\ rows[k].i = i /\ rows[j].r # rows[k].r /\ rows[j].amt > 0 /\ rows[k].amt > 0
                  /\ \A m \in Idx : rows[m].orig = 0
=============================================================================
