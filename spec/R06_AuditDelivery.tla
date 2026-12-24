------------------------- MODULE R06_AuditDelivery -------------------------
(* R06: 변경 이력과 외부 전달. 거래마다 금액은 1원이다. *)
EXTENDS Naturals, FiniteSets
CONSTANTS Txs, MaxTries, MaxCrashes,
  Design  \* "safe"
          \* "auditlater":     거래를 저장한 뒤 변경 이력을 따로 저장한다
          \* "sendfirst":      거래를 저장하기 전에 외부로 보낸다
          \* "memoryqueue":    보낼 것을 메모리에만 둔다
          \* "dropafterlimit": 여러 번 실패하면 버린다
          \* "rollbackonfail": 전달에 실패하면 내부 금액을 되돌린다

VARIABLES pc,       \* new, open(저장 중), saved, aborted
          amount, audit,
          outbox,   \* none, pending, acked, dead(담당자 목록), handled(담당자가 처리)
          tries, received, up, mem, crashes
vars == <<pc, amount, audit, outbox, tries, received, up, mem, crashes>>

TypeOK ==
  /\ pc \in [Txs -> {"new", "open", "saved", "aborted"}] /\ amount \in [Txs -> 0..1]
  /\ outbox \in [Txs -> {"none", "pending", "acked", "dead", "handled"}]
  /\ tries \in [Txs -> 0..MaxTries] /\ received \subseteq Txs /\ audit \subseteq Txs

Init == /\ pc = [t \in Txs |-> "new"] /\ amount = [t \in Txs |-> 0] /\ audit = {}
        /\ outbox = [t \in Txs |-> "none"] /\ tries = [t \in Txs |-> 0]
        /\ received = {} /\ up = TRUE /\ mem = {} /\ crashes = 0

Begin(t) == pc[t] = "new" /\ pc' = [pc EXCEPT ![t] = "open"]
  /\ UNCHANGED <<amount, audit, outbox, tries, received, up, mem, crashes>>
SendEarly(t) == Design = "sendfirst" /\ pc[t] = "open" /\ up /\ received' = received \cup {t}
  /\ UNCHANGED <<pc, amount, audit, outbox, tries, up, mem, crashes>>
\* 거래, 변경 이력, 보낼 것을 한 트랜잭션으로 저장한다
Commit(t) ==
  /\ pc[t] = "open" /\ pc' = [pc EXCEPT ![t] = "saved"] /\ amount' = [amount EXCEPT ![t] = 1]
  /\ audit' = IF Design = "auditlater" THEN audit ELSE audit \cup {t}
  /\ outbox' = IF Design = "memoryqueue" THEN outbox ELSE [outbox EXCEPT ![t] = "pending"]
  /\ mem' = IF Design \in {"auditlater", "memoryqueue"} THEN mem \cup {t} ELSE mem
  /\ UNCHANGED <<tries, received, up, crashes>>
AuditLater(t) == Design = "auditlater" /\ t \in mem /\ mem' = mem \ {t} /\ audit' = audit \cup {t}
  /\ UNCHANGED <<pc, amount, outbox, tries, received, up, crashes>>
SendFromMemory(t) == Design = "memoryqueue" /\ t \in mem /\ up
  /\ mem' = mem \ {t} /\ received' = received \cup {t} /\ outbox' = [outbox EXCEPT ![t] = "acked"]
  /\ UNCHANGED <<pc, amount, audit, tries, up, crashes>>
Crash ==
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1 /\ mem' = {}
  /\ pc' = [t \in Txs |-> IF pc[t] = "open" THEN "aborted" ELSE pc[t]]
  /\ UNCHANGED <<amount, audit, outbox, tries, received, up>>

Deliver(t) == outbox[t] = "pending" /\ up /\ received' = received \cup {t}
  /\ outbox' = [outbox EXCEPT ![t] = "acked"]
  /\ UNCHANGED <<pc, amount, audit, tries, up, mem, crashes>>
\* 전달됐지만 완료로 표시하기 전에 죽는다. 다시 보내므로 두 번 갈 수 있다
DeliverAckLost(t) == outbox[t] = "pending" /\ up /\ received' = received \cup {t}
  /\ UNCHANGED <<pc, amount, audit, outbox, tries, up, mem, crashes>>
DeliveryFails(t) ==
  /\ outbox[t] = "pending" /\ ~up /\ tries' = [tries EXCEPT ![t] = @ + 1]
  /\ outbox' = [outbox EXCEPT ![t] =
       IF tries[t] + 1 < MaxTries THEN "pending" ELSE IF Design = "dropafterlimit" THEN "none" ELSE "dead"]
  /\ amount' = IF Design = "rollbackonfail" THEN [amount EXCEPT ![t] = 0] ELSE amount
  /\ UNCHANGED <<pc, audit, received, up, mem, crashes>>
Operator(t) ==
  /\ outbox[t] = "dead"
  /\ \/ outbox' = [outbox EXCEPT ![t] = "pending"] /\ tries' = [tries EXCEPT ![t] = 0]
     \/ outbox' = [outbox EXCEPT ![t] = "handled"] /\ UNCHANGED tries
  /\ UNCHANGED <<pc, amount, audit, received, up, mem, crashes>>
Toggle == up' = ~up /\ UNCHANGED <<pc, amount, audit, outbox, tries, received, mem, crashes>>

Next == \/ Crash \/ Toggle
        \/ \E t \in Txs : \/ Begin(t) \/ SendEarly(t) \/ Commit(t) \/ AuditLater(t) \/ SendFromMemory(t)
                          \/ Deliver(t) \/ DeliverAckLost(t) \/ DeliveryFails(t) \/ Operator(t)
\* 담당자도 목록에 오른 건을 언젠가는 처리한다고 가정한다
Spec == Init /\ [][Next]_vars
        /\ \A t \in Txs : WF_vars(Deliver(t)) /\ WF_vars(Operator(t)) /\ WF_vars(SendFromMemory(t))

Saved(t) == pc[t] = "saved"
R06_03_SavedWithAudit == \A t \in Txs : Saved(t) => t \in audit
R06_04_OnlySavedDelivered == \A t \in received : Saved(t)
R06_04_EventuallyDelivered ==
  <>[]up => \A t \in Txs : Saved(t) ~> (t \in received \/ outbox[t] = "handled")
R06_05_FailureKeepsAmount == \A t \in Txs : Saved(t) => amount[t] = 1
R06_05_StaysListed ==
  \A t \in Txs : Saved(t) /\ t \notin received => outbox[t] \in {"pending", "dead", "handled"}

\* 도달 확인: 담당자 목록에 오른 뒤 결국 전달된다
NeverDeadWhileSaved == ~\E t \in Txs : outbox[t] = "dead" /\ t \notin received
=============================================================================
