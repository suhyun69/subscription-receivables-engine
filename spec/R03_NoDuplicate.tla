-------------------------- MODULE R03_NoDuplicate --------------------------
(* R03: 중복 청구와 중복 결제 방지.
   서로 영향을 주지 않는 두 부분을 상수로 나눠 검사한다.
   Part = "issue": 회차, 원본 청구, 대체 청구
   Part = "pay":   결제 시도, 외부 거래의 반영, 운영자 요청 *)
EXTENDS Integers, Sequences, FiniteSets
CONSTANTS Part, Workers, Periods, MaxAttempts,
  Design  \* "safe"
          \* "keybydate":       회차를 청구일로 식별한다
          \* "checktheninsert": 원본이 없는지 먼저 보고 나중에 따로 넣는다
          \* "reissueagain":    이미 대체됐는지 보지 않고 다시 발행한다
          \* "reissuelive":     취소하지 않은 청구를 대체한다
          \* "retrybills":      재시도할 때 채권을 새로 만든다
          \* "timeoutasfail":   응답이 없으면 실패로 본다
          \* "nodedupe":        같은 외부 거래가 다시 와도 반영한다
          \* "dropexcess":      잔액보다 많이 받은 돈을 버린다
          \* "rejectdeposit":   결제 결과를 기다리는 동안 들어온 입금을 기록하지 않는다
          \* "reregisterlive":  취소하지 않은 입금도 다시 등록한다
          \* "reregistertwice": 이미 다시 등록했는지 보지 않고 같은 취소 건을 또 다시 등록한다
          \* "resendrevives":   취소한 입금의 같은 등록 요청이 다시 오면 새로 등록한다
          \* "norequestid":     운영자 요청에 고유 번호가 없다

VARIABLES cyc, inv, wpc,
          st, pg, known, flips, recs, A, U, ar, arrived, opTries, opEffect
issueVars == <<cyc, inv, wpc>>
payVars == <<st, pg, known, flips, recs, A, U, ar, arrived, opTries, opEffect>>
vars == <<issueVars, payVars>>

P == 2                     \* 채권 금액
Ids == 1..MaxAttempts
Default(p) == p * 10       \* 회차의 원래 청구일
Min(a, b) == IF a < b THEN a ELSE b

TypeOK ==
  /\ wpc \in [Workers -> {0} \cup Periods]
  /\ st \in [Ids -> {"none", "sent", "unknown", "ok", "fail"}]
  /\ pg \in [Ids -> {"none", "charged", "declined"}]
  /\ A \in 0..P /\ U \in Nat

Init ==
  /\ cyc = {} /\ inv = {} /\ wpc = [w \in Workers |-> 0]
  /\ st = [i \in Ids |-> "none"] /\ pg = [i \in Ids |-> "none"] /\ known = {} /\ flips = 0
  /\ recs = <<>> /\ A = 0 /\ U = 0 /\ ar = 1 /\ arrived = FALSE /\ opTries = 0 /\ opEffect = 0

---------------------------------------------------------------------------
\* 회차와 청구
CreateCycle(p) ==
  /\ Cardinality(cyc) < Cardinality(Periods) + 1
  /\ IF Design = "keybydate" THEN ~\E c \in cyc : c.bill = Default(p)
                             ELSE ~\E c \in cyc : c.period = p
  /\ cyc' = cyc \cup {[no |-> Cardinality(cyc) + 1, period |-> p, bill |-> Default(p)]}
  /\ UNCHANGED <<inv, wpc>>
MoveBillDate(c) ==
  /\ c.bill = Default(c.period)
  /\ cyc' = (cyc \ {c}) \cup {[c EXCEPT !.bill = @ + 5]}
  /\ UNCHANGED <<inv, wpc>>

Original(p) == \E i \in inv : i.period = p /\ i.src = 0
NewId == Cardinality(inv) + 1
\* 여러 작업 프로세스가 같은 회차를 동시에 처리한다
Look(w, p) == /\ wpc[w] = 0 /\ (\E c \in cyc : c.period = p) /\ ~Original(p)
              /\ wpc' = [wpc EXCEPT ![w] = p] /\ UNCHANGED <<cyc, inv>>
Issue(w) ==
  /\ wpc[w] # 0 /\ NewId <= 4
  /\ inv' = IF Original(wpc[w]) /\ Design # "checktheninsert" THEN inv
            ELSE inv \cup {[id |-> NewId, period |-> wpc[w], src |-> 0, void |-> FALSE]}
  /\ wpc' = [wpc EXCEPT ![w] = 0] /\ UNCHANGED cyc
Void(i) == ~i.void /\ inv' = (inv \ {i}) \cup {[i EXCEPT !.void = TRUE]} /\ UNCHANGED <<cyc, wpc>>
Reissue(i) ==
  /\ NewId <= 4
  /\ i.void \/ Design = "reissuelive"
  /\ Design = "reissueagain" \/ ~\E j \in inv : j.src = i.id
  /\ inv' = inv \cup {[id |-> NewId, period |-> i.period, src |-> i.id, void |-> FALSE]}
  /\ UNCHANGED <<cyc, wpc>>
IssueNext ==
  /\ Part = "issue" /\ UNCHANGED payVars
  /\ \/ \E p \in Periods : CreateCycle(p) \/ \E w \in Workers : Look(w, p)
     \/ \E c \in cyc : MoveBillDate(c)
     \/ \E w \in Workers : Issue(w)
     \/ \E i \in inv : Void(i) \/ Reissue(i)

---------------------------------------------------------------------------
\* 결제와 수납
\* src는 이 수납이 대신하는 취소된 수납의 자리다. 0이면 처음 등록한 것이다
Record(txn, amt, src) ==
  LET a == Min(amt, P - A) IN
  /\ recs' = Append(recs, [txn |-> txn, amt |-> amt, alloc |-> a, src |-> src, void |-> FALSE])
  /\ A' = A + a /\ U' = IF Design = "dropexcess" THEN U ELSE U + amt - a
Recorded(txn) == \E k \in 1..Len(recs) : recs[k].txn = txn
NoRecord == UNCHANGED <<recs, A, U>>

NewAttempt(i) ==
  /\ st[i] = "none" /\ A < P /\ \A j \in Ids : j < i => st[j] \in {"ok", "fail"}
  /\ st' = [st EXCEPT ![i] = "sent"]
  /\ ar' = IF Design = "retrybills" /\ i > 1 THEN ar + 1 ELSE ar
  /\ NoRecord /\ UNCHANGED <<pg, known, flips, arrived, opTries, opEffect>>
\* 결제사가 요청을 처리한다. 우리는 응답을 받기 전까지 결과를 모른다
PgProcess(i) ==
  /\ st[i] # "none" /\ pg[i] = "none"
  /\ \E r \in {"charged", "declined"} : pg' = [pg EXCEPT ![i] = r]
  /\ NoRecord /\ UNCHANGED <<st, known, flips, ar, arrived, opTries, opEffect>>
Timeout(i) ==
  /\ st[i] = "sent"
  /\ st' = [st EXCEPT ![i] = IF Design = "timeoutasfail" THEN "fail" ELSE "unknown"]
  /\ NoRecord /\ UNCHANGED <<pg, known, flips, ar, arrived, opTries, opEffect>>
\* 결제사가 실패로 알렸던 거래를 뒤늦게 성공으로 바로잡는다
PgCorrects(i) ==
  /\ i \in known /\ pg[i] = "declined" /\ flips = 0
  /\ pg' = [pg EXCEPT ![i] = "charged"] /\ flips' = 1
  /\ NoRecord /\ UNCHANGED <<st, known, ar, arrived, opTries, opEffect>>
\* 응답, 웹훅, 조회. 같은 결과가 몇 번이든 올 수 있다
Learn(i) ==
  /\ pg[i] # "none" /\ Len(recs) < MaxAttempts + 3
  /\ known' = known \cup {i}
  /\ st' = [st EXCEPT ![i] = IF pg[i] = "charged" THEN "ok" ELSE "fail"]
  /\ IF pg[i] = "charged" /\ (Design = "nodedupe" \/ ~Recorded(i)) THEN Record(i, P, 0) ELSE NoRecord
  /\ UNCHANGED <<pg, flips, ar, arrived, opTries, opEffect>>
\* 고객이 계좌로 입금한다. 거래 번호 0
Deposit ==
  /\ ~arrived /\ arrived' = TRUE
  /\ IF Design = "rejectdeposit" /\ \E i \in Ids : st[i] \in {"sent", "unknown"}
     THEN NoRecord ELSE Record(0, P, 0)
  /\ UNCHANGED <<st, pg, known, flips, ar, opTries, opEffect>>
\* 잘못 등록한 입금을 취소한다. 기록은 남기고 충당과 미충당에서 뺀다(Q44)
CancelReceipt(k) ==
  /\ recs[k].txn = 0 /\ ~recs[k].void
  /\ recs' = [recs EXCEPT ![k].void = TRUE]
  /\ A' = A - recs[k].alloc /\ U' = U - (recs[k].amt - recs[k].alloc)
  /\ UNCHANGED <<st, pg, known, flips, ar, arrived, opTries, opEffect>>
Deposits == {k \in 1..Len(recs) : recs[k].txn = 0}
\* 담당자가 취소된 수납을 지정해 같은 거래번호로 다시 등록한다. 취소된 수납마다 한 번이다(Q45)
Reregister(k, amt) ==
  /\ recs[k].txn = 0 /\ Cardinality(Deposits) < 3
  /\ recs[k].void \/ Design = "reregisterlive"
  /\ Design = "reregistertwice" \/ ~\E j \in 1..Len(recs) : recs[j].src = k
  /\ Record(0, amt, k)
  /\ UNCHANGED <<st, pg, known, flips, ar, arrived, opTries, opEffect>>
\* 처음 등록 요청이 다시 온다. 안전한 설계에서는 취소됐더라도 아무 일도 일어나지 않는다
DepositAgain ==
  /\ Design = "resendrevives" /\ arrived /\ Cardinality(Deposits) < 3 /\ \A k \in Deposits : recs[k].void
  /\ Record(0, P, 0)
  /\ UNCHANGED <<st, pg, known, flips, ar, arrived, opTries, opEffect>>
\* 운영자가 요청을 보냈지만 응답을 못 받아 같은 요청을 다시 보낸다
OperatorSends ==
  /\ opTries < 2 /\ opTries' = opTries + 1
  /\ opEffect' = IF opEffect = 0 \/ Design = "norequestid" THEN opEffect + 1 ELSE opEffect
  /\ NoRecord /\ UNCHANGED <<st, pg, known, flips, ar, arrived>>
PayNext ==
  /\ Part = "pay" /\ UNCHANGED issueVars
  /\ \/ Deposit \/ DepositAgain \/ OperatorSends
     \/ \E k \in 1..Len(recs) : CancelReceipt(k) \/ \E x \in {1, P} : Reregister(k, x)
     \/ \E i \in Ids : NewAttempt(i) \/ PgProcess(i) \/ Timeout(i) \/ PgCorrects(i) \/ Learn(i)

Next == IssueNext \/ PayNext
Spec == Init /\ [][Next]_vars

---------------------------------------------------------------------------
R03_01_OneCyclePerPeriod == \A c, d \in cyc : c.period = d.period => c = d
R03_01_NumberStable == [][\A c \in cyc : \E d \in cyc' : d.no = c.no /\ d.period = c.period]_vars
R03_02_OneOriginal == \A p \in Periods : Cardinality({i \in inv : i.period = p /\ i.src = 0}) <= 1
R03_03_RetryKeepsReceivable == ar = 1
\* 결제사의 증거로 결과를 알게 된 시도(known)만 끝난 것으로 본다
R03_04_OneUnresolvedAttempt == Cardinality({i \in Ids : st[i] # "none" /\ i \notin known}) <= 1
R03_05_TransactionOnce ==
  /\ \A j, k \in 1..Len(recs) : recs[j].txn = recs[k].txn /\ recs[j].src = recs[k].src => j = k
  /\ \A j \in 1..Len(recs) : recs[j].src # 0 =>
       recs[recs[j].src].void /\ recs[recs[j].src].txn = recs[j].txn
  /\ \A j, k \in 1..Len(recs) : recs[j].txn = recs[k].txn /\ ~recs[j].void /\ ~recs[k].void => j = k
R03_06_ReplacesOneVoided ==
  \A j \in inv : j.src # 0 =>
    /\ \E i \in inv : i.id = j.src /\ i.void
    /\ \A k \in inv : k.src = j.src => k = j
RECURSIVE Sum(_)
Sum(s) == IF s = <<>> THEN 0 ELSE (IF Head(s).void THEN 0 ELSE Head(s).amt) + Sum(Tail(s))
R03_07_MoneyKept == A + U = Sum(recs) /\ (arrived => Recorded(0))
R03_08_RequestOnce == opEffect <= 1

\* 도달 확인
NeverReplacedTwice == ~\E i, j \in inv : i.src # 0 /\ j.src = i.id
NeverOverpaid == ~(U > 0 /\ Len(recs) >= 2)
\* 금액을 잘못 넣은 입금을 취소하고 바른 금액으로 다시 등록한다
NeverReregistered == ~\E k \in 1..Len(recs) :
  recs[k].src # 0 /\ ~recs[k].void /\ recs[k].amt # recs[recs[k].src].amt
=============================================================================
