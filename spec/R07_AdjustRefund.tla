------------------------- MODULE R07_AdjustRefund -------------------------
(* R07: 감액, 상각, 환불, 강제 취소와 승인. 3원짜리 채권 하나와 그 고객의 수납금이다.
   P 순확정액, A 유효 충당액, W 상각액, G 받은 돈, U 미충당 수납금
   줄인 것: 상각 취소와 감액 정정에도 승인이 필요하지만(Q04) 여기서는 승인 없이 언제든 일어나게 두었다.
   더 많은 경우를 허용하므로 통과하면 승인이 있을 때도 성립한다. 수납 취소(Q44)도 같다.
   담당자가 직접 송금하는 환불(Q43)은 결과를 등록할 때까지 requested로 남는 환불이다.
   강제 취소가 환불을 요청 중인 돈까지 건드리면 반영하지 않고 차이 건으로 넘긴다. 조사한 뒤 승인받아 반영하는 것(Q49)은
   쓸 수 있는 금액이 생긴 뒤에 일어나는 Chargeback과 같다. 반영하지 않고 차단만 푸는 것은 금액을 바꾸지 않아 모델에 없다. *)
EXTENDS Integers, FiniteSets
CONSTANTS Refunds,
  Design  \* "safe"
          \* "editinvoice":     감액할 때 확정 청구서의 금액을 고친다
          \* "creditisrefund":  감액하면 바로 돌려준 것으로 본다
          \* "chargebackkeeps": 강제 취소 때 충당을 풀지 않는다
          \* "staleapproval":   승인 뒤 잔액이 바뀌었는지 보지 않고 상각한다
          \* "overreverse":     이미 되돌린 상각을 빼지 않고 다시 되돌린다
          \* "overreversecredit": 이미 되돌린 감액을 빼지 않고 다시 되돌린다
          \* "reexecute":       같은 승인을 두 번 실행할 수 있다
          \* "editapproved":    승인된 금액과 다르게 실행한다
          \* "noreserve":       요청 중인 환불 금액을 묶지 않는다
          \* "cancelkeeps":     수납을 취소할 때 충당을 풀지 않는다
          \* "cancelheld":      환불을 요청 중인 수납도 취소할 수 있다
          \* "lateforce":       실패로 확정한 환불이 나중에 성공하면 풀린 돈이 남았는지 보지 않고 반영한다
          \* "unknownasfail":   환불 결과를 모르면 실패로 보고 금액을 푼다

VARIABLES invoice, P, A, W, G, U,
          appr,       \* 승인: [st, amt, snap, runs, done]
          wo,         \* 상각 거래: [amt, bal, rev]
          cr,         \* 감액 거래: [amt, rev]
          rf,         \* 환불: [st, amt]
          charged,    \* 강제 취소가 있었는가
          returned,   \* 기록용: 실제로 고객에게 돌아갔거나 취소로 없던 것이 된 돈
          open        \* 기록용: 결과의 증거가 아직 없는 환불
vars == <<invoice, P, A, W, G, U, appr, wo, cr, rf, charged, returned, open>>

Min(a, b) == IF a < b THEN a ELSE b
Max(a, b) == IF a > b THEN a ELSE b
B == P - A - W
Kinds == {"credit", "writeoff"}
RECURSIVE Sum(_)
Sum(S) == IF S = {} THEN 0 ELSE LET f == CHOOSE x \in S : TRUE IN rf[f].amt + Sum(S \ {f})
Held == IF Design = "noreserve" THEN 0 ELSE Sum({f \in Refunds : rf[f].st \in {"requested", "unknown"}})
Free == U - Held

TypeOK == /\ invoice \in 0..3 /\ P \in -3..6 /\ A \in 0..3 /\ W \in Int /\ U \in Int
          /\ rf \in [Refunds -> [st: {"none", "requested", "unknown", "ok", "fail"}, amt: 0..3]]
          /\ open \subseteq Refunds /\ returned \in 0..6

Init ==
  /\ invoice = 3 /\ P = 3 /\ A = 0 /\ W = 0 /\ G = 0 /\ U = 0
  /\ appr = [k \in Kinds |-> [st |-> "none", amt |-> 0, snap |-> <<0, 0, 0>>, runs |-> 0, done |-> 0]]
  /\ wo = [amt |-> 0, bal |-> 0, rev |-> 0] /\ cr = [amt |-> 0, rev |-> 0]
  /\ rf = [f \in Refunds |-> [st |-> "none", amt |-> 0]]
  /\ charged = FALSE /\ returned = 0 /\ open = {}

Receive(x) ==
  /\ G = 0 /\ G' = x
  /\ A' = A + Min(x, B) /\ U' = U + x - Min(x, B)
  /\ UNCHANGED <<invoice, P, W, appr, wo, rf, charged, returned, open, cr>>
Allocate(x) ==
  /\ x <= Free /\ x <= B /\ A' = A + x /\ U' = U - x
  /\ UNCHANGED <<invoice, P, W, G, appr, wo, rf, charged, returned, open, cr>>
Unallocate(x) ==
  /\ x <= A /\ A' = A - x /\ U' = U + x
  /\ UNCHANGED <<invoice, P, W, G, appr, wo, rf, charged, returned, open, cr>>

Approve(k, x) ==
  /\ appr[k].st \in {"none", "stale"} /\ appr[k].runs = 0 /\ (IF k = "credit" THEN x <= P ELSE x <= B)
  /\ appr' = [appr EXCEPT ![k] = [st |-> "approved", amt |-> x, snap |-> <<P, A, W>>, runs |-> 0, done |-> 0]]
  /\ UNCHANGED <<invoice, P, A, W, G, U, wo, rf, charged, returned, open, cr>>
Fresh(k) == appr[k].snap = <<P, A, W>>
Stale(k) ==
  /\ appr[k].st = "approved" /\ ~Fresh(k) /\ appr' = [appr EXCEPT ![k].st = "stale"]
  /\ UNCHANGED <<invoice, P, A, W, G, U, wo, rf, charged, returned, open, cr>>
Runnable(k) == \/ appr[k].st = "approved" /\ (Fresh(k) \/ Design = "staleapproval")
               \/ Design = "reexecute" /\ appr[k].st = "done" /\ appr[k].runs = 1
Amt(k) == IF Design = "editapproved" THEN appr[k].amt + 1 ELSE appr[k].amt
Done(k) == appr' = [appr EXCEPT ![k].st = "done", ![k].runs = @ + 1, ![k].done = Amt(k)]

\* 넘치는 만큼 상각을 먼저 되돌리고, 그래도 넘으면 충당을 푼다
RunCredit ==
  /\ Runnable("credit") /\ Done("credit")
  /\ LET x == Amt("credit")
         excess == Max(0, A + W - (P - x))
         undoW == Min(W, excess)
         undoA == excess - undoW
     IN /\ x <= P /\ P' = P - x /\ W' = W - undoW /\ wo' = [wo EXCEPT !.rev = @ + undoW]
        /\ cr' = [cr EXCEPT !.amt = @ + x]
        /\ A' = A - undoA
        /\ U' = IF Design = "creditisrefund" THEN U ELSE U + undoA
        /\ invoice' = IF Design = "editinvoice" THEN invoice - x ELSE invoice
  /\ UNCHANGED <<G, rf, charged, returned, open>>
RunWriteOff ==
  /\ Runnable("writeoff") /\ Done("writeoff")
  /\ W' = W + Amt("writeoff")
  /\ wo' = [amt |-> wo.amt + Amt("writeoff"), bal |-> B, rev |-> wo.rev]
  /\ UNCHANGED <<invoice, P, A, G, U, rf, charged, returned, open, cr>>
\* 상각한 뒤 돈이 들어오면 받은 만큼 되돌린다
ReverseWriteOff(x) ==
  /\ wo.amt > 0 /\ x <= wo.amt - (IF Design = "overreverse" THEN 0 ELSE wo.rev) /\ wo.rev < 3
  /\ W' = W - x /\ wo' = [wo EXCEPT !.rev = @ + x]
  /\ UNCHANGED <<invoice, P, A, G, U, appr, rf, charged, returned, open, cr>>
\* 잘못한 감액을 되돌린다. 확정 청구서와 감액 기록은 그대로 두고 순확정액만 다시 늘린다(Q41)
ReverseCredit(x) ==
  /\ cr.amt > 0 /\ x <= cr.amt - (IF Design = "overreversecredit" THEN 0 ELSE cr.rev) /\ cr.rev < 3
  /\ P' = P + x /\ cr' = [cr EXCEPT !.rev = @ + x]
  /\ UNCHANGED <<invoice, A, W, G, U, appr, wo, rf, charged, returned, open>>

RequestRefund(f, x) ==
  /\ rf[f].st = "none" /\ x <= Free
  /\ rf' = [rf EXCEPT ![f] = [st |-> "requested", amt |-> x]] /\ open' = open \cup {f}
  /\ UNCHANGED <<invoice, P, A, W, G, U, appr, wo, charged, returned, cr>>
RefundTimeout(f) ==
  /\ rf[f].st = "requested"
  /\ rf' = [rf EXCEPT ![f].st = IF Design = "unknownasfail" THEN "fail" ELSE "unknown"]
  /\ UNCHANGED <<invoice, P, A, W, G, U, appr, wo, charged, returned, open, cr>>
RefundConfirmed(f) ==
  /\ f \in open /\ open' = open \ {f} /\ returned' = returned + rf[f].amt
  /\ U' = U - rf[f].amt /\ rf' = [rf EXCEPT ![f].st = "ok"]
  /\ UNCHANGED <<invoice, P, A, W, G, appr, wo, charged, cr>>
RefundRejected(f) ==
  /\ f \in open /\ open' = open \ {f} /\ rf' = [rf EXCEPT ![f].st = "fail"]
  /\ UNCHANGED <<invoice, P, A, W, G, U, appr, wo, charged, returned, cr>>
\* 실패로 확정해 금액을 풀었는데 나중에 성공했다. 풀린 돈이 남아 있을 때만 반영하고, 이미 썼으면 차이 건만 남긴다(Q51)
RefundSucceedsLate(f) ==
  /\ rf[f].st = "fail" /\ f \notin open /\ (rf[f].amt <= Free \/ Design = "lateforce")
  /\ returned' = returned + rf[f].amt /\ U' = U - rf[f].amt /\ rf' = [rf EXCEPT ![f].st = "ok"]
  /\ UNCHANGED <<invoice, P, A, W, G, appr, wo, charged, open, cr>>
\* 카드사가 돈을 강제로 되찾아 간다. 미충당에서 먼저 빼고 모자라면 충당을 푼다
Chargeback(x) ==
  /\ ~charged /\ charged' = TRUE /\ x <= Free + A
  /\ returned' = returned + x
  /\ LET fromU == Min(Free, x) IN
     /\ U' = U - fromU
     /\ A' = IF Design = "chargebackkeeps" THEN A ELSE A - (x - fromU)
  /\ UNCHANGED <<invoice, P, W, G, appr, wo, rf, open, cr>>
\* 잘못 등록한 입금을 취소한다. 충당을 모두 풀고 받은 돈 전액을 뺀다. 이미 돌아간 돈이 있으면 못 한다(Q44)
CancelReceipt ==
  /\ G > 0 /\ G = A + U /\ (Held = 0 \/ Design = "cancelheld")
  /\ returned' = returned + G /\ U' = 0
  /\ A' = IF Design = "cancelkeeps" THEN A ELSE 0
  /\ UNCHANGED <<invoice, P, W, G, appr, wo, rf, charged, open, cr>>

Next ==
  \/ \E x \in 2..3 : Receive(x) \/ Chargeback(x)
  \/ \E x \in 1..2 : \/ Allocate(x) \/ Unallocate(x) \/ ReverseWriteOff(x) \/ ReverseCredit(x)
                     \/ \E k \in Kinds : Approve(k, x)
                     \/ \E f \in Refunds : RequestRefund(f, x)
  \/ \E k \in Kinds : Stale(k)
  \/ RunCredit \/ RunWriteOff \/ CancelReceipt
  \/ \E f \in Refunds : RefundTimeout(f) \/ RefundConfirmed(f) \/ RefundRejected(f) \/ RefundSucceedsLate(f)
Spec == Init /\ [][Next]_vars

R07_01_InvoiceUnchanged == [][invoice' = invoice]_vars
R07_03_ReleasedMoneyStays == U = G - A - returned
R07_04_ReturnedNotAllocated == A <= G - returned
R07_05_WriteOffApprovedWithinBalance ==
  wo.amt > 0 => wo.amt = appr["writeoff"].amt /\ wo.amt <= wo.bal
R07_06_ReversalWithinOriginal == wo.rev <= wo.amt /\ cr.rev <= cr.amt
R07_07_ApprovalUsedOnceAsIs ==
  \A k \in Kinds : appr[k].runs <= 1 /\ (appr[k].runs > 0 => appr[k].done = appr[k].amt)
R07_08_UnresolvedRefundReserved == Sum(open) <= U
\* 규칙은 아니지만 함께 성립해야 한다
BalanceNotNegative == B >= 0 /\ U >= 0 /\ W >= 0

\* 도달 확인: 감액 하나가 상각과 충당을 함께 되돌린다
NeverCreditUndoesBoth == ~(appr["credit"].runs = 1 /\ wo.rev > 0 /\ U > 0 /\ returned = 0 /\ W = 0 /\ P = 1)
\* 도달 확인: 감액으로 충당이 풀린 뒤 감액을 되돌려 미수가 다시 생긴다
NeverCreditTakenBack == ~(cr.rev > 0 /\ B > 0 /\ U > 0 /\ G = 3 /\ returned = 0)
\* 도달 확인: 완납된 채권이 수납 취소로 되살아난다
NeverCancelRevives == ~(G = 3 /\ returned = 3 /\ ~charged /\ B = 3 /\ \A f \in Refunds : rf[f].st = "none")
=============================================================================
