package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.InvoiceCorrection;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.Replacement;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;

@IntegrationTest
class InvoiceCorrectionTest extends AdjustmentFixture {

    @Test
    void R07_02_취소하면_원본과_취소_금액과_사유가_연결되고_채권은_남지_않는다() {
        ReceivableId id = issued(10_000);
        done(credit(id, 1_000));
        ReceiptId receipt = paid(id, 5_000, 5_000);
        done(writeOff(id, 2_000));
        InvoiceId original = effective(id);

        Approval executed = done(voidInvoice(original));

        Invoice note = documents(id).getLast();
        assertThat(note.kind()).isEqualTo(Invoice.Kind.VOID_NOTE);
        assertThat(note.voidsId()).isEqualTo(original);
        assertThat(note.amount()).isEqualTo(Money.won(-9_000));
        assertThat(note.reason()).isEqualTo("잘못 청구");
        assertThat(invoices.invoice(original).amount()).isEqualTo(Money.won(10_000));
        assertThat(invoices.effectiveInvoice(cycle(id))).isEmpty();
        assertAmounts(id, 0, 0, 0);
        assertThat(receivables.get(id).state()).isEqualTo(CollectionState.CLOSED_ADJUSTED);
        assertThat(unallocated(receipt)).isEqualTo(5_000);
        assertThat(posted(executed, id)).extracting(Movement::kind)
                .containsExactly(MovementKind.REVERSE_WRITE_OFF, MovementKind.UNALLOCATE, MovementKind.VOID);
        assertThat(posted(executed, id).getLast().invoiceId()).isEqualTo(note.id());
        assertThat(events(executed)).contains("INVOICE_VOIDED", "RECEIVABLE_ADJUSTED", "RECEIVABLE_SETTLED");
    }

    /** UAT-15. 재충당을 승인받지 않으면 받은 돈은 미충당으로 남는다(Q22). */
    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_UAT_15_취소하고_재발행하면_대체_청구가_취소된_청구를_가리키고_받은_돈은_미충당이_된다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 10_000, 10_000);
        InvoiceId original = effective(id);

        Approval executed = done(voidInvoice(original, replacement(8_000, false)));

        assertAmounts(id, 8_000, 0, 0);
        assertThat(unallocated(receipt)).isEqualTo(10_000);
        assertThat(documents(id)).extracting(Invoice::kind)
                .containsExactly(Invoice.Kind.ORIGINAL, Invoice.Kind.VOID_NOTE, Invoice.Kind.REPLACEMENT);
        Invoice replacement = documents(id).getLast();
        assertThat(replacement.replacesId()).isEqualTo(original);
        assertThat(replacement.rootId()).isEqualTo(original);
        assertThat(effective(id)).isEqualTo(replacement.id());
        assertThat(posted(executed, id)).extracting(Movement::kind)
                .containsExactly(MovementKind.UNALLOCATE, MovementKind.VOID, MovementKind.REISSUE_CHARGE);
        assertThat(count("receivables")).isEqualTo(1);
        assertThat(count("billing_cycles")).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R07.R07_03_ReleasedMoneyStays")
    void R07_03_재충당을_승인받으면_새_청구에_충당하고_남는_돈만_미충당이_된다() {
        ReceivableId id = issued(10_000);
        ReceiptId first = paid(id, 6_000, 6_000);
        ReceiptId second = paid(id, 4_000, 4_000);

        Approval executed = done(voidInvoice(effective(id), replacement(8_000, true)));

        assertAmounts(id, 8_000, 8_000, 0);
        assertThat(receivables.get(id).state()).isEqualTo(CollectionState.PAID);
        assertThat(unallocated(first)).isZero();
        assertThat(unallocated(second)).isEqualTo(2_000);
        assertThat(events(executed)).doesNotContain("RECEIVABLE_SETTLED", "RECEIVABLE_REOPENED");
    }

    @Test
    void 받은_돈보다_큰_청구로_재발행하면_모자라는_만큼_미수가_남는다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 10_000, 10_000);
        done(voidInvoice(effective(id), replacement(12_000, true)));
        assertAmounts(id, 12_000, 10_000, 0);
        assertThat(unallocated(receipt)).isZero();
    }

    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_먼저_취소한_청구를_나중에_재발행하고_대체_청구도_다시_대체할_수_있다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        done(voidInvoice(original));
        done(reissue(original, 9_000));
        InvoiceId first = effective(id);
        done(voidInvoice(first, replacement(7_000, false)));

        assertAmounts(id, 7_000, 0, 0);
        Invoice second = invoices.invoice(effective(id));
        assertThat(second.replacesId()).isEqualTo(first);
        assertThat(second.rootId()).isEqualTo(original);
        assertThat(documents(id)).filteredOn(document -> document.replacesId() != null)
                .extracting(Invoice::replacesId).containsExactly(original, first);
    }

    /** 명세의 reissuelive와 reissueagain. */
    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_취소하지_않았거나_이미_대체된_청구는_재발행할_수_없다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        assertThatThrownBy(() -> reissue(original, 9_000)).satisfies(is(ErrorCode.INVALID_STATE));

        done(voidInvoice(original, replacement(9_000, false)));
        assertThatThrownBy(() -> reissue(original, 9_000)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> voidInvoice(original)).satisfies(is(ErrorCode.INVALID_STATE));
    }

    /** 대체 청구까지 취소돼 금액이 승인할 때와 같아져도, 처음 청구는 이미 대체됐다. */
    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_승인한_뒤_다른_재발행이_끝났으면_금액이_같아도_실행되지_않는다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        done(voidInvoice(original));
        Approval late = approve(reissue(original, 9_000));
        done(reissue(original, 8_000));
        done(voidInvoice(effective(id)));
        assertAmounts(id, 0, 0, 0);

        assertThat(execute(late.id())).isEqualTo(ApprovalStatus.STALE);
        assertThat(replacements(id)).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_재발행을_동시에_실행해도_대체_청구는_하나다() {
        ReceivableId id = issued(10_000);
        ReceiptId receipt = paid(id, 10_000, 10_000);
        InvoiceId original = effective(id);
        List<Approval> approved = IntStream.range(0, 6)
                .mapToObj(i -> approve(voidInvoice(original, replacement(8_000, true)))).toList();

        var start = new CountDownLatch(1);
        List<ApprovalStatus> results;
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures = approved.stream().map(approval -> CompletableFuture.supplyAsync(() -> {
                await(start);
                return execute(approval.id());
            }, pool)).toList();
            start.countDown();
            results = futures.stream().map(CompletableFuture::join).toList();
        }

        assertThat(results).containsOnlyOnce(ApprovalStatus.EXECUTED);
        assertThat(results).filteredOn(ApprovalStatus.STALE::equals).hasSize(5);
        assertThat(replacements(id)).isEqualTo(1);
        assertAmounts(id, 8_000, 8_000, 0);
        assertThat(unallocated(receipt)).isEqualTo(2_000);
    }

    /** 앞선 재발행이 저장되기 전에 두 번째 연결이 시작하는 순서를 만든다. */
    @Test
    @TlaInvariant("R03.R03_06_ReplacesOneVoided")
    void R03_06_앞선_재발행이_끝나기_전에_온_재발행은_기다렸다가_실행되지_않는다() throws Exception {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        done(voidInvoice(original));
        Approval late = approve(reissue(original, 9_000));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var second = new CompletableFuture<ApprovalStatus>();
            run(Void.class, context -> {
                Invoice invoice = billing.addReplacement(context, original, DUE,
                        new PricedCharge(Money.won(8_000), List.of(fee(8_000)), Map.of()), "먼저 온 재발행");
                ledger.post(context, id,
                        NewMovement.ofInvoice(MovementKind.REISSUE_CHARGE, Money.won(8_000), invoice.id()));
                pool.execute(() -> {
                    try {
                        second.complete(execute(late.id()));
                    } catch (Throwable e) {
                        second.completeExceptionally(e);
                    }
                });
                awaitBlocked();
                return null;
            });
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ApprovalStatus.STALE);
        }
        assertThat(replacements(id)).isEqualTo(1);
        assertAmounts(id, 8_000, 0, 0);
    }

    @Test
    @TlaInvariant("R07.R07_07_ApprovalUsedOnceAsIs")
    void R07_07_취소를_승인한_뒤_금액이_바뀌면_실행되지_않는다() {
        ReceivableId id = issued(10_000);
        Approval approved = approve(voidInvoice(effective(id), replacement(8_000, false)));
        done(credit(id, 1_000));
        assertThat(execute(approved.id())).isEqualTo(ApprovalStatus.STALE);
        assertAmounts(id, 9_000, 0, 0);
        assertThat(replacements(id)).isZero();
    }

    @Test
    void 영원_청구도_취소하고_재발행할_수_있다() {
        ReceivableId id = issued(0);
        Approval free = done(voidInvoice(effective(id), replacement(0, false)));
        assertThat(posted(free, id)).isEmpty();
        done(voidInvoice(effective(id), replacement(5_000, false)));
        assertAmounts(id, 5_000, 0, 0);
    }

    @Test
    void 대체_청구의_납부기한은_늦출_수만_있다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        List<InvoiceLine> lines = List.of(fee(9_000));
        assertThatThrownBy(() -> voidInvoice(original, new Replacement(lines, DUE.minusDays(1), false)))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        done(voidInvoice(original, new Replacement(lines, DUE.plusDays(5), false)));
        assertThat(receivables.get(id).dueDate()).isEqualTo(DUE.plusDays(5));
        assertThat(invoices.invoice(effective(id)).dueDate()).isEqualTo(DUE.plusDays(5));
    }

    @Test
    void 잘못된_대체_청구나_조정_문서는_요청할_수_없다() {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        done(credit(id, 1_000));
        InvoiceId note = documents(id).getLast().id();
        assertThatThrownBy(() -> voidInvoice(note)).satisfies(is(ErrorCode.INVALID_STATE));

        var discount = new InvoiceLine(InvoiceLine.Type.FIXED_DISCOUNT, Money.won(-2_000), null, null, "할인");
        var wrongSign = new InvoiceLine(InvoiceLine.Type.FIXED_DISCOUNT, Money.won(1), null, null, "할인");
        var halfDays = new InvoiceLine(InvoiceLine.Type.PLAN_FEE, Money.won(1), 3, null, "요금");
        for (List<InvoiceLine> lines : List.of(List.<InvoiceLine>of(), List.of(fee(1_000), discount), List.of(wrongSign),
                List.of(halfDays))) {
            assertThatThrownBy(() -> voidInvoice(original, new Replacement(lines, DUE, false)))
                    .satisfies(is(ErrorCode.INVALID_REQUEST));
        }

        done(voidInvoice(original));
        assertThatThrownBy(() -> requests.correctInvoice(new InvoiceCorrection(original, false, null), "사유", key(), KIM))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> requests.correctInvoice(new InvoiceCorrection(original, false, replacement(1, true)), "사유",
                key(), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    private long replacements(ReceivableId id) {
        return documents(id).stream().filter(document -> document.kind() == Invoice.Kind.REPLACEMENT).count();
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 다른 연결이 락을 기다리기 시작할 때까지 기다린다. */
    private static void awaitBlocked() {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            for (int i = 0; i < 200; i++) {
                try (var rows = statement.executeQuery("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'""")) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(25);
            }
        } catch (java.sql.SQLException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("다른 거래가 락을 기다리지 않는다");
    }
}
