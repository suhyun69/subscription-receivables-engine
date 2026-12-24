--------------------- MODULE R01_SubscriptionContract ---------------------
(* R01: 요금제 버전, 구독 상태, 예약 변경.
   v1은 처음부터 파는 1원 요금제, v2는 1일부터 신규 고객에게만 파는 2원 요금제다. *)
EXTENDS Naturals, FiniteSets
CONSTANTS Subs, MaxDay,
  Design  \* "safe"
          \* "checkbefore":    판매 상태를 고를 때만 보고 시작할 때 다시 보지 않는다
          \* "bulkupdate":     가격을 바꿀 때 기존 구독까지 한꺼번에 바꾼다
          \* "applystale":     적용할 예약을 미리 읽어 두고, 취소됐는지 다시 보지 않는다
          \* "invoicefirst":   예약 변경보다 회차 확정을 먼저 한다
          \* "blindrestore":   미납을 모두 내면 상태를 보지 않고 이용 중으로 바꾼다
          \* "nopreviewcheck": 확인한 예상 결과와 비교하지 않고 적용한다
          \* "forceheld":      보류된 예약을 다시 확인받지 않고 적용한다
          \* "editversion":    발행한 요금제를 고치고 청구 금액은 요금제를 참조한다

VARIABLES day, sale, price,
          sub,        \* [st, ver, joined]
          chg,        \* 예약 변경 [st, kind, eff, seen, re]. re는 보류된 뒤 다시 확인받았는가
          picked,     \* 미리 읽어 둔 예약 ("applystale"만 쓴다)
          basis,      \* 예상 금액의 계산 근거. 청구나 수납이 일어나면 바뀐다
          invoices,
          onSale,     \* 기록용: 시작하는 순간 실제로 판매 중이었는가
          withdrawn,  \* 기록용: 고객이 취소한 예약
          applied,    \* 기록용: 예약이 적용된 횟수
          appliedAs   \* 기록용: 적용할 때 확인한 결과와 실제 결과가 같았는가
vars == <<day, sale, price, sub, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

Versions == {"v1", "v2"}
Eff == [v1 |-> 0, v2 |-> 1]
Kinds == {"upgrade", "pause", "cancel"}
NoChg == [st |-> "none", kind |-> "upgrade", eff |-> 0, seen |-> 0, re |-> FALSE]

TypeOK ==
  /\ day \in 0..MaxDay
  /\ sale \in [Versions -> {"on", "off"}] /\ price \in [Versions -> 1..3]
  /\ sub \in [Subs -> [st: {"none", "chosen", "active", "paused", "suspended", "cancelled"},
                       ver: Versions, joined: Versions]]
  /\ chg \in [Subs -> [st: {"none", "scheduled", "applied", "withdrawn", "held"},
                       kind: Kinds, eff: 0..MaxDay+1, seen: 0..1, re: BOOLEAN]]
  /\ invoices \subseteq [s: Subs, day: 0..MaxDay, ver: Versions, amount: 1..3]

Init ==
  /\ day = 0 /\ sale = [v \in Versions |-> "on"] /\ price = [v1 |-> 1, v2 |-> 2]
  /\ sub = [s \in Subs |-> [st |-> "none", ver |-> "v1", joined |-> "v1"]]
  /\ chg = [s \in Subs |-> NoChg] /\ picked = {} /\ basis = [s \in Subs |-> 0]
  /\ invoices = {} /\ onSale = [s \in Subs |-> TRUE]
  /\ withdrawn = {} /\ applied = [s \in Subs |-> 0] /\ appliedAs = [s \in Subs |-> TRUE]

Tick == day < MaxDay /\ day' = day + 1
        /\ UNCHANGED <<sale, price, sub, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

StopSale(v) == sale[v] = "on" /\ sale' = [sale EXCEPT ![v] = "off"]
        /\ UNCHANGED <<day, price, sub, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

Choose(s, v) ==
  /\ sub[s].st = "none" /\ sale[v] = "on" /\ day >= Eff[v]
  /\ sub' = [sub EXCEPT ![s] = [st |-> "chosen", ver |-> v, joined |-> v]]
  /\ UNCHANGED <<day, sale, price, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

Start(s) ==
  /\ sub[s].st = "chosen"
  /\ IF sale[sub[s].ver] = "on" \/ Design = "checkbefore"
     THEN /\ sub' = [sub EXCEPT ![s].st = "active"]
          /\ onSale' = [onSale EXCEPT ![s] = sale[sub[s].ver] = "on"]
     ELSE sub' = [sub EXCEPT ![s].st = "none"] /\ UNCHANGED onSale
  /\ UNCHANGED <<day, sale, price, chg, picked, basis, invoices, withdrawn, applied, appliedAs>>

BulkUpdate ==
  /\ Design = "bulkupdate" /\ day >= Eff["v2"]
  /\ sub' = [s \in Subs |-> IF sub[s].st = "active" THEN [sub[s] EXCEPT !.ver = "v2"] ELSE sub[s]]
  /\ UNCHANGED <<day, sale, price, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

EditVersion ==
  /\ Design = "editversion" /\ price["v1"] = 1 /\ price' = [price EXCEPT !["v1"] = 3]
  /\ UNCHANGED <<day, sale, sub, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

\* 고객이 예상 결과를 확인하고 다음 회차부터 적용하도록 예약한다
Schedule(s, k) ==
  /\ chg[s].st = "none"
  /\ sub[s].st = "active" \/ (k = "cancel" /\ sub[s].st \in {"paused", "suspended"})
  /\ chg' = [chg EXCEPT ![s] = [st |-> "scheduled", kind |-> k, eff |-> day + 1, seen |-> basis[s], re |-> FALSE]]
  /\ UNCHANGED <<day, sale, price, sub, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

Withdraw(s) ==
  /\ chg[s].st \in {"scheduled", "held"}
  /\ chg' = [chg EXCEPT ![s].st = "withdrawn"] /\ withdrawn' = withdrawn \cup {s}
  /\ UNCHANGED <<day, sale, price, sub, picked, basis, invoices, onSale, applied, appliedAs>>

\* 보류된 예약의 새 예상 결과를 다시 확인받는다. 적용일은 그대로라 바로 적용할 차례가 된다 (Q36)
Reconfirm(s) ==
  /\ chg[s].st = "held"
  /\ chg' = [chg EXCEPT ![s] = [@ EXCEPT !.st = "scheduled", !.seen = basis[s], !.re = TRUE]]
  /\ UNCHANGED <<day, sale, price, sub, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

\* 청구나 수납이 일어나 예상 금액이 달라진다
Disturb(s) ==
  /\ basis[s] = 0 /\ sub[s].st # "none" /\ basis' = [basis EXCEPT ![s] = 1]
  /\ UNCHANGED <<day, sale, price, sub, chg, picked, invoices, onSale, withdrawn, applied, appliedAs>>

Due(s) == day >= chg[s].eff
Pick(s) ==
  /\ Design = "applystale" /\ chg[s].st = "scheduled" /\ Due(s) /\ s \notin picked
  /\ picked' = picked \cup {s}
  /\ UNCHANGED <<day, sale, price, sub, chg, basis, invoices, onSale, withdrawn, applied, appliedAs>>

Apply(s) ==
  /\ IF Design = "applystale" THEN s \in picked
     ELSE Due(s) /\ (chg[s].st = "scheduled" \/ (Design = "forceheld" /\ chg[s].st = "held"))
  /\ picked' = picked \ {s}
  /\ LET k == chg[s].kind
         same == chg[s].seen = basis[s]
         ok == /\ k = "cancel" \/ sub[s].st = "active"
               /\ k # "upgrade" \/ same \/ Design = "nopreviewcheck" \/ chg[s].st = "held"
     IN IF ok
        THEN /\ chg' = [chg EXCEPT ![s].st = "applied"]
             /\ applied' = [applied EXCEPT ![s] = @ + 1]
             /\ appliedAs' = [appliedAs EXCEPT ![s] = k # "upgrade" \/ same]
             /\ sub' = [sub EXCEPT ![s] = CASE k = "upgrade" -> [@ EXCEPT !.ver = "v2"]
                                            [] k = "pause"   -> [@ EXCEPT !.st = "paused"]
                                            [] k = "cancel"  -> [@ EXCEPT !.st = "cancelled"]]
        ELSE chg' = [chg EXCEPT ![s].st = "held"] /\ UNCHANGED <<applied, appliedAs, sub>>
  /\ UNCHANGED <<day, sale, price, basis, invoices, onSale, withdrawn>>

Suspend(s) == sub[s].st = "active" /\ sub' = [sub EXCEPT ![s].st = "suspended"]
        /\ UNCHANGED <<day, sale, price, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>
\* 이용정지는 미납을 모두 내면, 일시정지는 고객이 원하면 풀린다
Restore(s) ==
  /\ sub[s].st \in {"suspended", "paused"} \/ (Design = "blindrestore" /\ sub[s].st = "cancelled")
  /\ sub' = [sub EXCEPT ![s].st = "active"]
  /\ UNCHANGED <<day, sale, price, chg, picked, basis, invoices, onSale, withdrawn, applied, appliedAs>>

\* 그날까지 적용할 변경이 남았거나 적용하지 못했으면 회차를 확정하지 않는다 (Q16, Q32)
Invoice(s) ==
  /\ sub[s].st = "active" /\ ~\E i \in invoices : i.s = s /\ i.day = day
  /\ Design = "invoicefirst" \/ ~(chg[s].st \in {"scheduled", "held"} /\ Due(s))
  /\ invoices' = invoices \cup {[s |-> s, day |-> day, ver |-> sub[s].ver, amount |-> price[sub[s].ver]]}
  /\ UNCHANGED <<day, sale, price, sub, chg, picked, basis, onSale, withdrawn, applied, appliedAs>>

Next ==
  \/ Tick \/ BulkUpdate \/ EditVersion
  \/ \E v \in Versions : StopSale(v)
  \/ \E s \in Subs : \/ Start(s) \/ Withdraw(s) \/ Reconfirm(s) \/ Disturb(s) \/ Pick(s) \/ Apply(s)
                     \/ Suspend(s) \/ Restore(s) \/ Invoice(s)
                     \/ \E v \in Versions : Choose(s, v)
                     \/ \E k \in Kinds : Schedule(s, k)
Spec == Init /\ [][Next]_vars

R01_01_StartOnlyOnSale == \A s \in Subs : onSale[s]

\* 신규 전용 가격으로 청구된 구독은 그 가격으로 가입했거나 스스로 바꾼 구독뿐이다
R01_02_NewPriceOnlyForTarget ==
  \A i \in invoices : i.ver = "v2" =>
    /\ i.day >= Eff["v2"]
    /\ \/ sub[i.s].joined = "v2"
       \/ applied[i.s] > 0 /\ chg[i.s].kind = "upgrade" /\ i.day >= chg[i.s].eff

R01_04_AppliedOnceUnlessCancelled ==
  \A s \in Subs : /\ applied[s] <= 1
                  /\ s \in withdrawn => applied[s] = 0
                  /\ applied[s] = 1 => day >= chg[s].eff
R01_04_AppliedBeforeInvoice ==
  \A i \in invoices : chg[i.s].st \in {"scheduled", "held"} => i.day < chg[i.s].eff

Allowed == {<<"none", "chosen">>, <<"chosen", "none">>, <<"chosen", "active">>,
            <<"active", "paused">>, <<"active", "suspended">>, <<"active", "cancelled">>,
            <<"paused", "active">>, <<"paused", "cancelled">>,
            <<"suspended", "active">>, <<"suspended", "cancelled">>}
R01_05_AllowedTransitions ==
  [][\A s \in Subs : sub'[s].st # sub[s].st => <<sub[s].st, sub'[s].st>> \in Allowed]_vars

R01_06_AppliedAsPreviewed == \A s \in Subs : appliedAs[s]

Shown(i) == IF Design = "editversion" THEN price[i.ver] ELSE i.amount
R01_07_InvoiceUnchanged ==
  [][\A i \in invoices : i \in invoices' /\ Shown(i)' = Shown(i)]_vars

\* 도달 확인: 요금제를 바꾸기 전과 후의 청구가 모두 있고 금액이 다르다
NeverBothPrices == ~\E i, j \in invoices : i.s = j.s /\ i.amount # j.amount
\* 도달 확인: 보류됐던 요금제 변경이 다시 확인받아 적용되고, 바뀐 요금으로 청구된다
NeverBilledAfterReconfirm ==
  ~\E i \in invoices : LET c == chg[i.s] IN
     c.re /\ c.st = "applied" /\ c.kind = "upgrade" /\ sub[i.s].joined = "v1" /\ i.ver = "v2"
=============================================================================
