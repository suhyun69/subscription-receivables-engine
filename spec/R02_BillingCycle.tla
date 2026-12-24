------------------------- MODULE R02_BillingCycle -------------------------
(* R02: 회차의 날짜와 금액.
   달력은 길이가 4, 2, 4, 3, 4일인 달 다섯 개로 줄였다. 첫 달 4일이 1월 31일, 둘째 달 2일이
   2월 28일에 해당한다. 납부기한은 확정일 하루 뒤로 줄였다. 일할 계산(R02-04)은 테스트로 확인한다. *)
EXTENDS Integers, Sequences, FiniteSets
CONSTANTS MaxDay,
  Design  \* "safe"
          \* "drift":       다음 시작일을 직전 시작일의 날짜로 정한다
          \* "shiftdue":    결제 예정일을 옮길 때 납부기한도 옮긴다
          \* "latecollect": 결제 예정일을 납부기한 뒤로도 옮긴다
          \* "doublecount": 즉시 변경의 차액을 다음 회차에도 넣는다
          \* "nocap":       할인 합계에 상한이 없다
          \* "overwrite":   확정 뒤 조정 거래 없이 금액을 다시 계산한다
          \* "skiptotoday": 멈췄다 살아나면 오늘이 속한 회차만 확정한다
          \* "duefromstart": 늦게 확정해도 납부기한을 이용 시작일부터 센다

VARIABLES today, cycles, owed, anchor, price, changes, recs
vars == <<today, cycles, owed, anchor, price, changes, recs>>

Len5 == <<4, 2, 4, 3, 4>>
Before(m) == CASE m = 1 -> 0 [] m = 2 -> 4 [] m = 3 -> 6 [] m = 4 -> 10 [] m = 5 -> 13
Min(a, b) == IF a < b THEN a ELSE b
AnchorDate(m, a) == Before(m) + Min(a, Len5[m])
Boundary(d, a) == CHOOSE x \in {AnchorDate(m, a) : m \in 1..5} :
  x > d /\ \A y \in {AnchorDate(m, a) : m \in 1..5} : y > d => x <= y
MonthOf(d) == CHOOSE m \in 1..5 : d > Before(m) /\ d <= Before(m) + Len5[m]
DayIn(d) == d - Before(MonthOf(d))
Join == 4
n == Len(cycles)

Discounts == {<<0, 0>>, <<1, 3>>}   \* <<50% 할인 여부, 정액 할인>>
Disc(base, d) ==
  LET pct == (base * d[1]) \div 2
  IN IF Design = "nocap" THEN pct + d[2] ELSE pct + Min(d[2], base - pct)

TypeOK ==
  /\ today \in 1..MaxDay /\ anchor \in {2, 4} /\ price \in 1..6
  /\ Len(owed) = n /\ changes \subseteq {"up", "down", "credit"}

Init == /\ today = Join /\ cycles = <<>> /\ owed = <<>> /\ anchor = 4
        /\ price = 4 /\ changes = {} /\ recs = {}

Tick == today < MaxDay /\ today' = today + 1 /\ UNCHANGED <<cycles, owed, anchor, price, changes, recs>>

\* 오래된 회차부터 하나씩 확정한다. 며칠 멈췄어도 밀린 것을 차례로 따라잡는다
NextStart ==
  IF n = 0 THEN Join
  ELSE IF Design = "skiptotoday" /\ today >= Boundary(cycles[n].end, anchor)
       THEN CHOOSE x \in {AnchorDate(m, anchor) : m \in 1..5} :
              x <= today /\ Boundary(x, anchor) > today
       ELSE cycles[n].end
Finalize(d) ==
  /\ today >= NextStart
  /\ LET s == NextStart
         e == Boundary(s, IF Design = "drift" THEN DayIn(s) ELSE anchor)
         amt == price - Disc(price, d)
     IN /\ cycles' = Append(cycles, [no |-> n + 1, start |-> s, end |-> e, anchor |-> anchor,
              issued |-> today, collect |-> today,
              due |-> (IF Design = "duefromstart" THEN s ELSE today) + 1,
              base |-> price, disc |-> Disc(price, d), amount |-> amt])
        /\ owed' = Append(owed, amt)
  /\ recs' = IF Design = "doublecount" /\ "up" \in changes
             THEN recs \cup {[ch |-> "up", kind |-> "next", cyc |-> n + 1, amt |-> 1]} ELSE recs
  /\ UNCHANGED <<today, anchor, price, changes>>

\* 기준일 변경은 다음 미확정 회차부터 적용되고 그 사이가 보정 회차가 된다
ChangeAnchor == n > 0 /\ anchor = 4 /\ anchor' = 2 /\ UNCHANGED <<today, cycles, owed, price, changes, recs>>

\* 결제 예정일은 납부기한까지만 옮길 수 있다 (Q35)
MoveCollect(i) ==
  /\ cycles[i].collect = cycles[i].issued
  /\ cycles[i].collect + 1 <= cycles[i].due \/ Design = "latecollect"
  /\ cycles' = [cycles EXCEPT ![i].collect = @ + (IF Design = "latecollect" THEN 2 ELSE 1),
                              ![i].due = IF Design = "shiftdue" THEN @ + 1 ELSE @]
  /\ UNCHANGED <<today, owed, anchor, price, changes, recs>>

Current == n > 0 /\ cycles[n].start <= today /\ today < cycles[n].end
\* 업그레이드는 바로 적용하고 차액을 추가 청구한다
Upgrade ==
  /\ Current /\ changes \cap {"up", "down"} = {}
  /\ price' = 6 /\ changes' = changes \cup {"up"}
  /\ recs' = recs \cup {[ch |-> "up", kind |-> "add", cyc |-> n, amt |-> 1]}
  /\ owed' = [owed EXCEPT ![n] = @ + 1]
  /\ UNCHANGED <<today, cycles, anchor>>
\* 다운그레이드는 다음 회차부터다
Downgrade ==
  /\ Current /\ changes \cap {"up", "down"} = {}
  /\ price' = 2 /\ changes' = changes \cup {"down"}
  /\ recs' = recs \cup {[ch |-> "down", kind |-> "next", cyc |-> n + 1, amt |-> -2]}
  /\ UNCHANGED <<today, cycles, owed, anchor>>
Credit(i) ==
  /\ "credit" \notin changes /\ owed[i] > 0
  /\ changes' = changes \cup {"credit"}
  /\ recs' = recs \cup {[ch |-> "credit", kind |-> "credit", cyc |-> i, amt |-> -1]}
  /\ owed' = [owed EXCEPT ![i] = @ - 1]
  /\ UNCHANGED <<today, cycles, anchor, price>>
Overwrite(i) ==
  /\ Design = "overwrite" /\ owed[i] # price /\ owed' = [owed EXCEPT ![i] = price]
  /\ UNCHANGED <<today, cycles, anchor, price, changes, recs>>

DoFinalize == \E d \in Discounts : Finalize(d)
Next == \/ Tick \/ DoFinalize \/ ChangeAnchor \/ Upgrade \/ Downgrade
        \/ \E i \in 1..n : MoveCollect(i) \/ Credit(i) \/ Overwrite(i)
Spec == Init /\ [][Next]_vars /\ WF_vars(DoFinalize)

\* 회차의 끝(= 다음 회차의 시작)은 언제나 계약의 기준일이고, 없으면 그 달의 말일이다
R02_02_BoundaryFollowsAnchor ==
  \A i \in 1..n : LET c == cycles[i] IN
    /\ DayIn(c.end) = Min(c.anchor, Len5[MonthOf(c.end)])
    /\ c.end > c.start
R02_03_CollectDateOnly ==
  [][\A i \in 1..n : cycles'[i].collect # cycles[i].collect =>
       /\ cycles'[i].start = cycles[i].start /\ cycles'[i].end = cycles[i].end
       /\ cycles'[i].due = cycles[i].due]_vars
R02_03_CollectByDue == \A i \in 1..n : cycles[i].collect <= cycles[i].due
R02_05_ChangeRecordedOnce ==
  \A c \in changes \cap {"up", "down"} : Cardinality({r \in recs : r.ch = c}) = 1
R02_07_DiscountWithinBase ==
  \A i \in 1..n : cycles[i].disc <= cycles[i].base /\ cycles[i].amount >= 0
RECURSIVE Total(_)
Total(S) == IF S = {} THEN 0 ELSE LET r == CHOOSE x \in S : TRUE IN r.amt + Total(S \ {r})
R02_09_OnlyAdjustmentsChangeAmount ==
  \A i \in 1..n : owed[i] = cycles[i].amount + Total({r \in recs : r.cyc = i /\ r.kind \in {"add", "credit"}})
R02_10_NoGapNoDuplicate ==
  \A i \in 1..n : i > 1 => cycles[i].start = cycles[i-1].end
R02_10_DueNotBeforeIssue == \A i \in 1..n : cycles[i].due >= cycles[i].issued
\* 청구 작업이 다시 돌기만 하면 밀린 회차가 결국 모두 확정된다
R02_10_CatchesUp == (today = MaxDay) ~> (n > 0 /\ cycles[n].end > MaxDay)

\* 도달 확인: 밀린 회차 두 개가 같은 날 확정된다
NeverCatchUpSameDay == ~\E i, j \in 1..n : i # j /\ cycles[i].issued = cycles[j].issued
=============================================================================
