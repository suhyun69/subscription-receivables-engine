--------------------------- MODULE R04_Collection ---------------------------
(* R04: 재시도, 연체, 이용정지와 해지. 채권 하나의 회수 과정이다. *)
EXTENDS Integers, FiniteSets
CONSTANTS MaxDay, DueDay, MaxRetry, MaxCrashes,
  Design  \* "safe"
          \* "timeoutasfail":  응답이 없으면 확정 실패로 처리한다
          \* "resetoncard":    결제수단을 바꾸면 재시도 횟수를 0으로 되돌린다
          \* "notifyafter":    실패를 저장한 뒤 메모리에서 안내를 요청한다
          \* "failisoverdue":  결제에 실패하면 연체로 본다
          \* "cancelwaives":   해지하면 남은 채권을 없앤다
          \* "checkatprepare": 결제를 준비할 때만 잔액을 보고 보낼 때 다시 보지 않는다
          \* "countdirect":    고객이 직접 낸 결제도 자동결제 횟수에 넣는다
          \* "resetoncharge":  추가 청구나 재발행으로 회수를 다시 시작하면 횟수를 0으로 되돌린다

VARIABLES day, owed, paid, sub, stopped, used, cards,
          st, pg, notice, mem, crashes,
          charges,    \* 확정한 뒤 추가 청구나 재발행이 있었는가
          badSend     \* 기록용: 보내는 순간 받을 돈이 없었거나 회수가 중단돼 있었다
vars == <<day, owed, paid, sub, stopped, used, cards, st, pg, notice, mem, crashes, badSend, charges>>

Auto == 1..(MaxRetry + 2)    \* 자동결제. 한도보다 하나 많게 두어 한도를 넘을 수 있게 한다
Direct == 0                  \* 고객이 직접 내는 결제 한 건(Q47)
Ids == Auto \cup {Direct}
Unresolved(i) == st[i] \in {"prepared", "sent", "unknown"}
LastRetryDay == DueDay       \* 둘 다 청구일 7일 뒤다(Q06, Q08)
Bal == owed - paid
Sent(i) == st[i] \in {"sent", "unknown", "ok", "fail"}

TypeOK ==
  /\ day \in 0..MaxDay /\ owed \in 0..3 /\ paid \in 0..3 /\ charges \in 0..1 /\ used \in 0..(MaxRetry + 3)
  /\ sub \in {"active", "suspended", "cancelled"}
  /\ pg \in [Ids -> {"none", "charged", "declined"}]

Init ==
  /\ day = 0 /\ owed = 2 /\ paid = 0 /\ sub = "active" /\ stopped = FALSE /\ used = 0 /\ cards = 0
  /\ st = [i \in Ids |-> "none"] /\ pg = [i \in Ids |-> "none"]
  /\ notice = {} /\ mem = {} /\ crashes = 0 /\ badSend = FALSE /\ charges = 0

Tick == day < MaxDay /\ day' = day + 1
  /\ UNCHANGED <<owed, paid, sub, stopped, used, cards, st, pg, notice, mem, crashes, badSend, charges>>

Prepare(i) ==
  /\ i \in Auto /\ st[i] = "none" /\ \A j \in Auto : j < i => st[j] \in {"ok", "fail", "dropped"}
  /\ ~Unresolved(Direct)
  /\ Bal > 0 /\ ~stopped /\ used <= MaxRetry
  /\ st' = [st EXCEPT ![i] = "prepared"]
  /\ UNCHANGED <<day, owed, paid, sub, stopped, used, cards, pg, notice, mem, crashes, badSend, charges>>
Dispatch(i) ==
  /\ st[i] = "prepared"
  /\ IF (Bal > 0 /\ ~stopped) \/ Design = "checkatprepare"
     THEN /\ st' = [st EXCEPT ![i] = "sent"] /\ used' = used + 1
          /\ badSend' = (badSend \/ Bal = 0 \/ stopped)
     ELSE st' = [st EXCEPT ![i] = "dropped"] /\ UNCHANGED <<used, badSend, charges>>
  /\ UNCHANGED <<day, owed, paid, sub, stopped, cards, pg, notice, mem, crashes, charges>>
\* 고객이 기다리므로 준비와 전송 저장을 한 번에 한다. 자동결제를 모두 쓴 뒤에도 낼 수 있고 횟수에 들지 않는다(Q47)
CustomerPays ==
  /\ st[Direct] = "none" /\ \A j \in Ids : ~Unresolved(j)
  /\ Bal > 0 /\ ~stopped
  /\ st' = [st EXCEPT ![Direct] = "sent"] /\ used' = IF Design = "countdirect" THEN used + 1 ELSE used
  /\ UNCHANGED <<day, owed, paid, sub, stopped, cards, pg, notice, mem, crashes, badSend, charges>>
PgProcess(i) ==
  /\ Sent(i) /\ pg[i] = "none"
  /\ \E r \in {"charged", "declined"} : pg' = [pg EXCEPT ![i] = r]
  /\ UNCHANGED <<day, owed, paid, sub, stopped, used, cards, st, notice, mem, crashes, badSend, charges>>

\* 안전한 설계는 실패와 안내 요청을 한 트랜잭션으로 저장한다
Fail(i) ==
  /\ st' = [st EXCEPT ![i] = "fail"]
  /\ IF Design = "notifyafter" THEN mem' = mem \cup {i} /\ UNCHANGED notice
                               ELSE notice' = notice \cup {i} /\ UNCHANGED mem
Timeout(i) ==
  /\ st[i] = "sent"
  /\ IF Design = "timeoutasfail" THEN Fail(i)
     ELSE st' = [st EXCEPT ![i] = "unknown"] /\ UNCHANGED <<notice, mem>>
  /\ UNCHANGED <<day, owed, paid, sub, stopped, used, cards, pg, crashes, badSend, charges>>
Learn(i) ==
  /\ st[i] \in {"sent", "unknown"} /\ pg[i] # "none"
  /\ IF pg[i] = "charged"
     THEN st' = [st EXCEPT ![i] = "ok"] /\ paid' = owed /\ UNCHANGED <<notice, mem>>
     ELSE Fail(i) /\ UNCHANGED paid
  /\ UNCHANGED <<day, owed, sub, stopped, used, cards, pg, crashes, badSend, charges>>
NotifyFromMemory(i) ==
  /\ i \in mem /\ mem' = mem \ {i} /\ notice' = notice \cup {i}
  /\ UNCHANGED <<day, owed, paid, sub, stopped, used, cards, st, pg, crashes, badSend, charges>>
Crash ==
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1 /\ mem' = {}
  /\ UNCHANGED <<day, owed, paid, sub, stopped, used, cards, st, pg, notice, badSend, charges>>

Deposit == Bal > 0 /\ paid' = owed
  /\ UNCHANGED <<day, owed, sub, stopped, used, cards, st, pg, notice, mem, crashes, badSend, charges>>
\* 추가 청구나 재발행으로 받을 돈이 늘어난다. 회수가 끝났으면 다시 시작하되 횟수는 이어서 세고,
\* 중단된 회수는 다시 시작하지 않는다(Q34, Q37, Q42)
AddCharge ==
  /\ charges = 0 /\ charges' = 1 /\ owed' = owed + 1
  /\ used' = IF Design = "resetoncharge" THEN 0 ELSE used
  /\ UNCHANGED <<day, paid, sub, stopped, cards, st, pg, notice, mem, crashes, badSend>>
StopCollection == ~stopped /\ stopped' = TRUE
  /\ UNCHANGED <<day, owed, paid, sub, used, cards, st, pg, notice, mem, crashes, badSend, charges>>
ChangeCard ==
  /\ cards = 0 /\ cards' = 1 /\ used' = IF Design = "resetoncard" THEN 0 ELSE used
  /\ UNCHANGED <<day, owed, paid, sub, stopped, st, pg, notice, mem, crashes, badSend, charges>>
ChangeSub(to) ==
  /\ sub # "cancelled" /\ to # sub
  \* 카드 만료로 멈춘 회수는 횟수가 남아도 마지막 재시도일이 지나면 정지한다(Q46). 만료인지는 나누지 않아 더 넓게 허용한다
  /\ to = "suspended" => (used > MaxRetry \/ day > LastRetryDay) /\ Bal > 0
  /\ to = "active" => Bal = 0
  /\ sub' = to /\ owed' = IF Design = "cancelwaives" /\ to = "cancelled" THEN paid ELSE owed
  /\ UNCHANGED <<day, paid, stopped, used, cards, st, pg, notice, mem, crashes, badSend, charges>>

Next == \/ Tick \/ Crash \/ Deposit \/ StopCollection \/ ChangeCard \/ AddCharge \/ CustomerPays
        \/ \E to \in {"active", "suspended", "cancelled"} : ChangeSub(to)
        \/ \E i \in Ids : \/ Prepare(i) \/ Dispatch(i) \/ PgProcess(i) \/ Timeout(i)
                          \/ Learn(i) \/ NotifyFromMemory(i)
Spec == Init /\ [][Next]_vars /\ \A i \in Ids : WF_vars(NotifyFromMemory(i))

R04_01_FailOnlyWithEvidence ==
  \A i \in Ids : /\ st[i] \in {"none", "prepared", "dropped", "sent", "unknown", "ok", "fail"}
                 /\ st[i] = "fail" => pg[i] = "declined"
                 /\ st[i] = "ok" => pg[i] = "charged"
R04_02_RetryLimit == Cardinality({i \in Auto : Sent(i)}) <= 1 + MaxRetry
R04_02_DirectNotCounted == used = Cardinality({i \in Auto : Sent(i)})
R04_04_FailureNotified == \A i \in Ids : (st[i] = "fail") ~> (i \in notice)

ShownOverdue == IF Design = "failisoverdue" THEN Bal > 0 /\ \E i \in Ids : st[i] = "fail"
                                            ELSE Bal > 0 /\ day > DueDay
R04_05_OverdueByDueDate == ShownOverdue <=> (day > DueDay /\ Bal > 0)
R04_06_SubscriptionKeepsReceivable == [][sub' # sub => owed' = owed /\ paid' = paid]_vars
R04_07_NoSendWhenNothingToCollect == ~badSend

\* 도달 확인: 결제를 준비한 뒤 완납돼 보내지 않은 시도가 있다
NeverDropped == ~(Bal = 0 /\ \E i \in Ids : st[i] = "dropped")
\* 도달 확인: 결제로 완납된 뒤 추가 청구가 생겨 다시 결제한다
NeverCollectedAgain == ~(charges = 1 /\ Bal = 0 /\ \E i, j \in Ids : i < j /\ st[i] = "ok" /\ st[j] = "ok")
\* 도달 확인: 자동결제를 모두 실패한 뒤 고객이 직접 내서 완납된다
NeverPaidDirectly == ~(st[Direct] = "ok" /\ Bal = 0 /\ Cardinality({i \in Auto : st[i] = "fail"}) = 1 + MaxRetry)
=============================================================================
