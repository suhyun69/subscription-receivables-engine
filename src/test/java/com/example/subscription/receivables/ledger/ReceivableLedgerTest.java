package com.example.subscription.receivables.ledger;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(LedgerScenario.class)
class ReceivableLedgerTest {

    private static final LocalDate MAR_2 = LocalDate.of(2026, 3, 2);
    private static final LocalDate DUE = LocalDate.of(2026, 3, 9);

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    LedgerScenario scenario;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    ReceivableQueries queries;
    @Autowired
    TestData data;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;

    // R08-01

    @Test
    @TlaInvariant("R08.R08_01_BalanceEquation")
    void R08_01_발생_10000원에서_3000원을_차감하고_5000원을_충당하면_잔액은_2000원이다() {
        var id = scenario.opened(customer, 10_000);
        scenario.principal(customer, id, MovementKind.CREDIT, 3_000, null);
        scenario.allocate(customer, id, 5_000, null);

        var saved = queries.get(id);
        assertThat(saved.observedState()).isEqualTo("P=7000,A=5000,W=0");
        assertThat(saved.balance()).isEqualTo(Money.won(2_000));
        assertThat(queries.movements(id)).extracting(Movement::kind)
                .containsExactly(MovementKind.ORIGIN, MovementKind.CREDIT, MovementKind.ALLOCATE);
        assertLedgerMatches(id);
    }

    /** 잘못된 설계 lostupdate: 두 거래가 같은 잔액을 읽고 계산한 값으로 덮어쓴다. */
    @Test
    @TlaInvariant("R08.R08_01_BalanceEquation")
    void R08_01_여러_거래가_동시에_같은_채권을_바꿔도_기록의_합과_잔액이_같다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        inParallel(12, i -> scenario.allocate(customer, id, 700, null));
        assertThat(queries.get(id).balance()).isEqualTo(Money.won(10_000 - 12 * 700));
        assertLedgerMatches(id);
    }

    /** 잘못된 설계 stalecheck: 읽어 둔 잔액으로 한도를 확인한다. */
    @Test
    void 동시에_충당해도_잔액보다_많이_충당되지_않는다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        var results = inParallel(6, i -> {
            try {
                scenario.allocate(customer, id, 4_000, null);
                return true;
            } catch (BusinessException e) {
                assertThat(e.code()).isEqualTo(ErrorCode.BALANCE_CHANGED);
                return false;
            }
        });
        assertThat(results).filteredOn(ok -> ok).hasSize(2);
        assertThat(queries.get(id).balance()).isEqualTo(Money.won(2_000));
        assertLedgerMatches(id);
    }

    /** 정해진 씨앗으로 무작위 변동을 만들고, 원장과 따로 센 금액과 비교한다. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4})
    @TlaInvariant({"R08.R08_01_BalanceEquation", "R08.R08_02_AfterIsRunningSum", "R08.R08_03_QueryIsSum",
            "R08.R08_03_PastAnswerStable", "R05.R05_08_PaidOnlyByAllocation"})
    void R08_01_무작위로_바꿔도_기록의_합과_잔액이_같고_지난_답이_바뀌지_않는다(long seed) {
        var random = new Random(seed);
        var id = scenario.opened(customer, 10_000);
        long p = 10_000;
        long a = 0;
        long w = 0;
        var reversible = new ArrayList<Movement>();
        var left = new HashMap<Movement, Long>();
        var pastAnswers = new HashMap<LocalDate, Map<LocalDate, Money>>();
        int accepted = 0;

        for (int step = 0; step < 120; step++) {
            LocalDate today = BusinessTime.dateOf(clock.instant());
            long amount = 1 + random.nextInt(4_000);
            LocalDate occurredOn = today.minusDays(random.nextInt(4));
            var kinds = List.of(MovementKind.ADD_CHARGE, MovementKind.CREDIT, MovementKind.ALLOCATE, MovementKind.WRITE_OFF,
                    MovementKind.UNALLOCATE);
            MovementKind kind = kinds.get(random.nextInt(kinds.size()));
            Movement original = null;
            if (kind == MovementKind.UNALLOCATE) {
                if (reversible.isEmpty()) {
                    continue;
                }
                original = reversible.get(random.nextInt(reversible.size()));
                kind = switch (original.kind()) {
                    case ADD_CHARGE -> MovementKind.REVERSE_ADD_CHARGE;
                    case CREDIT -> MovementKind.REVERSE_CREDIT;
                    case WRITE_OFF -> MovementKind.REVERSE_WRITE_OFF;
                    default -> MovementKind.UNALLOCATE;
                };
                if (kind == MovementKind.UNALLOCATE) {
                    // 충당 취소의 한도는 collections가 지킨다. 여기서는 한도 안에서만 만든다.
                    amount = Math.min(amount, left.get(original));
                    if (amount == 0) {
                        continue;
                    }
                }
            }
            long signed = kind.balanceSign() * amount;
            long nextP = p + (kind.part() == MovementKind.Part.PRINCIPAL ? signed : 0);
            long nextA = a - (kind.part() == MovementKind.Part.ALLOCATED ? signed : 0);
            long nextW = w - (kind.part() == MovementKind.Part.WRITTEN_OFF ? signed : 0);
            boolean allowed = nextP >= 0 && nextA >= 0 && nextW >= 0 && nextP - nextA - nextW >= 0
                    && (original == null || amount <= left.get(original));
            try {
                Movement saved = change(id, kind, amount, occurredOn, original);
                assertThat(allowed).as("%d단계 %s %d", step, kind, amount).isTrue();
                accepted++;
                p = nextP;
                a = nextA;
                w = nextW;
                if (original == null) {
                    reversible.add(saved);
                    left.put(saved, amount);
                } else {
                    left.merge(original, -amount, Long::sum);
                }
            } catch (BusinessException e) {
                assertThat(e.code()).isEqualTo(ErrorCode.BALANCE_CHANGED);
                assertThat(allowed).as("%d단계 %s %d", step, kind, amount).isFalse();
            }
            var saved = queries.get(id);
            assertThat(saved.observedState()).isEqualTo("P=" + p + ",A=" + a + ",W=" + w);
            assertThat(saved.state() == CollectionState.PAID).isEqualTo(a == p && a > 0);
            assertLedgerMatches(id);

            if (random.nextInt(4) == 0) {
                // 하루가 끝났다. 그날까지 알던 것으로 구한 답을 적어 둔다.
                clock.moveTo(today.plusDays(1));
                var answers = new HashMap<LocalDate, Money>();
                for (LocalDate asOf = MAR_2.minusDays(4); !asOf.isAfter(today); asOf = asOf.plusDays(1)) {
                    answers.put(asOf, queries.balanceAsOf(id, asOf, endOf(today)));
                }
                pastAnswers.put(today, answers);
            }
        }

        assertThat(accepted).isGreaterThan(40);
        var rows = queries.movements(id);
        pastAnswers.forEach((known, answers) -> answers.forEach((asOf, answer) -> {
            assertThat(queries.balanceAsOf(id, asOf, endOf(known))).isEqualTo(answer);
            assertThat(answer.amount()).isEqualTo(rows.stream()
                    .filter(row -> !row.postingDate().isAfter(asOf) && !BusinessTime.dateOf(row.recordedAt()).isAfter(known))
                    .mapToLong(row -> row.amount().amount()).sum());
        }));
    }

    @Test
    void 금액이_0보다_작아지는_변동은_거부하고_아무것도_남기지_않는다() {
        var id = scenario.opened(customer, 10_000);
        scenario.allocate(customer, id, 6_000, null);
        assertThatThrownBy(() -> scenario.allocate(customer, id, 4_001, null)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        // 충당된 돈을 먼저 풀지 않고 감액할 수 없다.
        assertThatThrownBy(() -> scenario.principal(customer, id, MovementKind.CREDIT, 4_001, null))
                .satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThatThrownBy(() -> scenario.writeOff(customer, id, 4_001)).satisfies(is(ErrorCode.BALANCE_CHANGED));
        assertThat(queries.movements(id)).hasSize(2);
        assertLedgerMatches(id);
    }

    @Test
    void 정정은_같은_채권의_원래_거래를_가리키고_누계가_원래_금액을_넘지_않는다() {
        var id = scenario.opened(customer, 10_000);
        var writeOff = scenario.writeOff(customer, id, 3_000);
        scenario.writeOff(customer, id, 5_000);
        scenario.reverse(customer, id, MovementKind.REVERSE_WRITE_OFF, 2_000, writeOff.id());
        // 상각액이 6,000원 남아 있어도 이 거래에서 되돌릴 수 있는 것은 1,000원이다.
        assertThatThrownBy(() -> scenario.reverse(customer, id, MovementKind.REVERSE_WRITE_OFF, 1_001, writeOff.id()))
                .satisfies(is(ErrorCode.BALANCE_CHANGED));
        scenario.reverse(customer, id, MovementKind.REVERSE_WRITE_OFF, 1_000, writeOff.id());

        assertThatThrownBy(() -> scenario.reverse(customer, id, MovementKind.REVERSE_CREDIT, 1, writeOff.id()))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> scenario.reverse(customer, id, MovementKind.REVERSE_WRITE_OFF, 1, null))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
        var other = scenario.opened(customer, 10_000);
        assertThatThrownBy(() -> scenario.reverse(customer, other, MovementKind.REVERSE_WRITE_OFF, 1, writeOff.id()))
                .satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    // R08-02

    @Test
    @TlaInvariant("R08.R08_02_AfterIsRunningSum")
    void R08_02_모든_변동에_시점과_유형과_원본과_변동_후_잔액이_있다() {
        var id = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 5));
        var allocated = scenario.allocate(customer, id, 6_000, LocalDate.of(2026, 3, 4));
        var writtenOff = scenario.writeOff(customer, id, 4_000);
        var reversed = scenario.reverse(customer, id, MovementKind.REVERSE_WRITE_OFF, 1_000, writtenOff.id());

        var rows = queries.movements(id);
        assertThat(rows).hasSize(4);
        assertThat(rows).extracting(Movement::seq).containsExactly(1, 2, 3, 4);
        assertThat(rows).extracting(row -> row.balanceAfter().amount()).containsExactly(10_000L, 4_000L, 0L, 1_000L);
        assertThat(rows).extracting(Movement::reason).containsOnly("정정 사유");
        assertThat(rows.getFirst().invoiceId()).isNotNull();
        assertThat(rows.get(1)).isEqualTo(allocated);
        assertThat(allocated.allocationId()).isNotNull();
        assertThat(allocated.occurredOn()).isEqualTo(LocalDate.of(2026, 3, 4));
        assertThat(allocated.recordedAt()).isEqualTo(clock.instant());
        assertThat(rows.get(3)).isEqualTo(reversed);
        assertThat(reversed.reverses()).isEqualTo(writtenOff.id());
    }

    /** 잘못된 설계 fixrow: 잘못 적은 변동을 고친다. */
    @Test
    @TlaInvariant("R08.R08_02_AppendOnly")
    void R08_02_기록된_변동은_고치거나_지울_수_없고_정정해도_그대로다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        var credit = scenario.principal(customer, id, MovementKind.CREDIT, 3_000, null);
        var before = queries.movements(id);
        scenario.reverse(customer, id, MovementKind.REVERSE_CREDIT, 3_000, credit.id());
        assertThat(queries.movements(id)).startsWith(before.toArray(Movement[]::new)).hasSize(3);

        try (var connection = TestPostgres.connectAsApp(); var statement = connection.createStatement()) {
            for (String sql : List.of("UPDATE receivable_movements SET amount = -1", "DELETE FROM receivable_movements",
                    "TRUNCATE receivable_movements")) {
                assertThatThrownBy(() -> statement.execute(sql)).hasMessageContaining("permission denied");
            }
        }
    }

    // R08-03, UAT-14

    /** 잘못된 설계 lastbalance: 마지막 기록의 변동 후 잔액을 과거 잔액으로 쓴다. */
    @Test
    @TlaInvariant({"R08.R08_03_QueryIsSum", "R08.R08_03_PastAnswerStable"})
    void UAT_14_R08_03_지금_아는_그날의_잔액과_그날_알고_있던_잔액을_모두_조회한다() {
        var id = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 5));
        scenario.principal(customer, id, MovementKind.CREDIT, 3_000, null);
        clock.moveTo(LocalDate.of(2026, 3, 10));
        // 3월 4일에 들어온 돈을 10일에야 확인했다. 마지막 기록의 변동 후 잔액은 2,000원이다.
        scenario.allocate(customer, id, 5_000, LocalDate.of(2026, 3, 4));
        Instant now = clock.instant();

        assertThat(queries.balanceAsOf(id, LocalDate.of(2026, 3, 1), now)).isEqualTo(Money.ZERO);
        assertThat(queries.balanceAsOf(id, MAR_2, now)).isEqualTo(Money.won(10_000));
        assertThat(queries.balanceAsOf(id, LocalDate.of(2026, 3, 4), now)).isEqualTo(Money.won(5_000));
        assertThat(queries.balanceAsOf(id, LocalDate.of(2026, 3, 5), now)).isEqualTo(Money.won(2_000));
        assertThat(queries.balanceAsOf(id, LocalDate.of(2026, 3, 4), endOf(LocalDate.of(2026, 3, 4)))).isEqualTo(Money.won(10_000));
        assertThat(queries.balanceAsOf(id, LocalDate.of(2026, 3, 5), endOf(LocalDate.of(2026, 3, 9)))).isEqualTo(Money.won(7_000));
    }

    @Test
    void 그날의_끝까지_알던_것에_다음_날_0시의_기록은_들지_않는다() {
        var id = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 3));
        clock.advance(Duration.ofHours(-10));
        scenario.allocate(customer, id, 1_000, MAR_2);
        assertThat(queries.balanceAsOf(id, MAR_2, endOf(MAR_2))).isEqualTo(Money.won(10_000));
        assertThat(queries.balanceAsOf(id, MAR_2, clock.instant())).isEqualTo(Money.won(9_000));
    }

    /** 어제 시작해 아직 끝나지 않은 거래가 있으면, 끝난 뒤에 답한다. 먼저 답하면 다시 물었을 때 답이 바뀐다. */
    @Test
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_진행_중인_거래가_있으면_끝난_뒤에_답해서_다시_물어도_같다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        var posted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var posting = CompletableFuture.runAsync(() -> scenario.run(customer, null, context -> {
                ledger.post(context, id, NewMovement.writeOff(Money.won(1_000)));
                posted.countDown();
                await(release);
                return null;
            }), pool);
            await(posted);
            clock.moveTo(LocalDate.of(2026, 3, 3));
            var asked = CompletableFuture.supplyAsync(() -> queries.balanceAsOf(id, MAR_2, endOf(MAR_2)), pool);
            awaitLockWait();
            assertThat(asked).isNotDone();
            // 다른 고객의 조회는 기다리지 않는다.
            var other = scenario.opened(CustomerId.newId(), 5_000);
            assertThat(queries.balanceAsOf(other, LocalDate.of(2026, 3, 3), clock.instant())).isEqualTo(Money.won(5_000));
            release.countDown();
            posting.get(10, TimeUnit.SECONDS);
            assertThat(asked.get(10, TimeUnit.SECONDS)).isEqualTo(Money.won(9_000));
        }
        assertThat(queries.balanceAsOf(id, MAR_2, endOf(MAR_2))).isEqualTo(Money.won(9_000));
    }

    // R04-05, R05-08

    /** 잘못된 설계 failisoverdue: 연체는 납부기한과 미수잔액으로만 정해진다. */
    @Test
    @TlaInvariant("R04.R04_05_OverdueByDueDate")
    void R04_05_납부기한이_지났고_미수가_있을_때만_연체다() {
        var id = scenario.opened(customer, 10_000);
        assertThat(queries.get(id).overdueOn(DUE)).isFalse();
        assertThat(queries.get(id).overdueOn(DUE.plusDays(1))).isTrue();

        clock.moveTo(DUE.plusDays(1));
        var partial = scenario.allocate(customer, id, 9_999, null);
        assertThat(queries.get(id).state()).isEqualTo(CollectionState.PARTIALLY_PAID);
        assertThat(queries.get(id).overdueOn(DUE.plusDays(1))).isTrue();

        scenario.allocate(customer, id, 1, null);
        assertThat(queries.get(id).overdueOn(DUE.plusDays(1))).isFalse();
        scenario.unallocate(customer, id, 1, partial.allocationId());
        assertThat(queries.get(id).overdueOn(DUE.plusDays(1))).isTrue();
    }

    /** 잘못된 설계 zeroispaid: 잔액이 0이면 완납으로 본다. */
    @Test
    @TlaInvariant("R05.R05_08_PaidOnlyByAllocation")
    void R05_08_충당액이_순확정액과_같고_0보다_클_때만_완납이다() {
        var paid = scenario.opened(customer, 10_000);
        assertThat(queries.get(paid).state()).isEqualTo(CollectionState.OPEN);
        scenario.principal(customer, paid, MovementKind.CREDIT, 3_000, null);
        var allocated = scenario.allocate(customer, paid, 7_000, null);
        assertThat(queries.get(paid).state()).isEqualTo(CollectionState.PAID);
        scenario.unallocate(customer, paid, 7_000, allocated.allocationId());
        assertThat(queries.get(paid).state()).isEqualTo(CollectionState.OPEN);

        var zero = scenario.opened(CustomerId.newId(), 0);
        assertThat(queries.get(zero).state()).isEqualTo(CollectionState.ZERO_CHARGE);

        var adjusted = scenario.opened(customer, 10_000);
        scenario.principal(customer, adjusted, MovementKind.CREDIT, 10_000, null);
        assertThat(queries.get(adjusted).state()).isEqualTo(CollectionState.CLOSED_ADJUSTED);

        var writtenOff = scenario.opened(customer, 10_000);
        scenario.allocate(customer, writtenOff, 9_000, null);
        scenario.writeOff(customer, writtenOff, 1_000);
        assertThat(queries.get(writtenOff).state()).isEqualTo(CollectionState.CLOSED_WRITTEN_OFF);
    }

    /** 잘못된 설계 setpaid: 운영자가 완납으로 바꾼다. 충당액만 바꾸면 등식이 깨지고, 상태를 저장하는 열은 없다. */
    @Test
    @TlaInvariant("R05.R05_08_PaidOnlyByAllocation")
    void R05_08_상태만_완납으로_바꿀_방법이_없다() throws Exception {
        scenario.opened(customer, 10_000);
        try (var connection = TestPostgres.connectAsApp(); var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute("UPDATE receivables SET balance = 0")).hasMessageContaining("ck_ar_balance");
            assertThatThrownBy(() -> statement.execute("UPDATE receivables SET status = 'PAID'")).hasMessageContaining("status");
        }
    }

    // 납부기한 연장(Q33)

    @Test
    void 미수가_없을_때만_납부기한을_늦추고_변경_전후를_남긴다() {
        var id = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 16));
        LocalDate extended = LocalDate.of(2026, 3, 23);
        assertThatThrownBy(() -> extend(id, extended)).satisfies(is(ErrorCode.INVALID_STATE));
        scenario.allocate(customer, id, 9_999, null);
        assertThatThrownBy(() -> extend(id, extended)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(queries.get(id).dueDate()).isEqualTo(DUE);

        scenario.allocate(customer, id, 1, null);
        assertThatThrownBy(() -> extend(id, DUE.minusDays(1))).satisfies(is(ErrorCode.INVALID_REQUEST));
        extend(id, extended);
        scenario.principal(customer, id, MovementKind.ADD_CHARGE, 2_000, null);
        assertThat(queries.get(id).overdueOn(extended)).isFalse();
        assertThat(queries.get(id).overdueOn(extended.plusDays(1))).isTrue();
        assertThat(jdbc.sql("""
                SELECT (before_value ->> 'dueDate') || '>' || (after_value ->> 'dueDate') FROM audit_logs
                WHERE action = 'RECEIVABLE_DUE_DATE_EXTENDED'""").query(String.class).list())
                .containsExactly("2026-03-09>2026-03-23");
    }

    // 결과 전달, 조회

    @Test
    void 잔액이_0이_되거나_다시_생길_때만_알린다() {
        var id = scenario.opened(customer, 10_000);
        assertThat(events()).isEmpty();
        scenario.allocate(customer, id, 4_000, null);
        assertThat(events()).isEmpty();
        var last = scenario.allocate(customer, id, 6_000, null);
        assertThat(events()).containsExactly("RECEIVABLE_SETTLED:PAID");
        scenario.unallocate(customer, id, 1_000, last.allocationId());
        scenario.unallocate(customer, id, 1_000, last.allocationId());
        assertThat(events()).containsExactly("RECEIVABLE_SETTLED:PAID", "RECEIVABLE_REOPENED:");
        scenario.writeOff(customer, id, 2_000);
        assertThat(events()).containsExactly("RECEIVABLE_SETTLED:PAID", "RECEIVABLE_REOPENED:",
                "RECEIVABLE_SETTLED:CLOSED_WRITTEN_OFF");
    }

    /** 완납 채권의 감액처럼 한 거래에서 여러 번 기록할 때 중간 상태를 고객에게 알리지 않는다. */
    @Test
    void 한_거래에서_여러_번_기록하면_처음과_마지막만_비교해_한_번_알린다() {
        var id = scenario.opened(customer, 10_000);
        var partial = scenario.writeOff(customer, id, 4_000);
        scenario.run(customer, null, context -> {
            ledger.post(context, id, new NewMovement(MovementKind.REVERSE_WRITE_OFF, Money.won(4_000), null, null, partial.id()));
            return ledger.post(context, id, NewMovement.writeOff(Money.won(10_000)));
        });
        assertThat(events()).containsExactly("RECEIVABLE_SETTLED:CLOSED_WRITTEN_OFF");
        assertThat(lastEventAmount()).isEqualTo(6_000);

        // 0원에서 시작해 0원으로 끝나면 알릴 것이 없다.
        var original = queries.movements(id).getLast();
        var again = scenario.run(customer, null, context -> {
            ledger.post(context, id, new NewMovement(MovementKind.REVERSE_WRITE_OFF, Money.won(5_000), null, null, original.id()));
            return ledger.post(context, id, NewMovement.writeOff(Money.won(5_000)));
        });
        assertThat(events()).hasSize(1);

        scenario.run(customer, null, context -> {
            ledger.post(context, id, new NewMovement(MovementKind.REVERSE_WRITE_OFF, Money.won(1_000), null, null, original.id()));
            return ledger.post(context, id, new NewMovement(MovementKind.REVERSE_WRITE_OFF, Money.won(2_000), null, null, again.id()));
        });
        assertThat(events()).containsExactly("RECEIVABLE_SETTLED:CLOSED_WRITTEN_OFF", "RECEIVABLE_REOPENED:");
        assertThat(lastEventAmount()).isEqualTo(3_000);
    }

    @Test
    void 이의_제기를_표시하고_풀면_이력이_남고_금액은_그대로다() {
        var id = scenario.opened(customer, 10_000);
        var before = queries.get(id);
        dispute(customer, id, true);
        assertThat(queries.get(id)).usingRecursiveComparison().ignoringFields("disputed").isEqualTo(before);
        assertThat(queries.get(id).disputed()).isTrue();
        assertThatThrownBy(() -> dispute(customer, id, true)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> dispute(CustomerId.newId(), id, false)).isInstanceOf(IllegalStateException.class);
        dispute(customer, id, false);
        assertThat(queries.get(id)).isEqualTo(before);
        assertThatThrownBy(() -> dispute(customer, id, false)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(jdbc.sql("""
                SELECT action || ' ' || (before_value ->> 'disputed') || '>' || (after_value ->> 'disputed') || ' ' || actor_id
                FROM audit_logs WHERE action LIKE 'RECEIVABLE_DISPUTE%' ORDER BY ctid""").query(String.class).list())
                .containsExactly("RECEIVABLE_DISPUTED false>true kim", "RECEIVABLE_DISPUTE_RESOLVED true>false kim");
        assertThat(queries.movements(id)).hasSize(1);
    }

    @Test
    void 잠그지_않은_고객의_채권은_바꿀_수_없다() {
        var id = scenario.opened(customer, 10_000);
        CustomerId other = CustomerId.newId();
        assertThatThrownBy(() -> scenario.writeOff(other, id, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> scenario.run(other, null, context -> {
            ledger.extendDueDate(context, id, DUE.plusDays(1));
            return null;
        })).isInstanceOf(IllegalStateException.class);
        assertThat(queries.movements(id)).hasSize(1);
    }

    @Test
    void 미수가_있는_채권을_기한이_오래된_것부터_주고_구독의_합을_구한다() {
        var subscription = data.subscription(customer, MAR_2);
        var april = data.receivable(data.finalizedCycle(subscription, 2, LocalDate.of(2026, 4, 2), LocalDate.of(2026, 5, 2)), Money.won(2_000));
        var march = data.receivable(data.finalizedCycle(subscription, 1, MAR_2, LocalDate.of(2026, 4, 2)), Money.won(1_000));
        var paidCycle = data.finalizedCycle(subscription, 3, LocalDate.of(2026, 5, 2), LocalDate.of(2026, 6, 2));
        var zero = data.receivable(paidCycle, Money.ZERO);
        data.receivable(CustomerId.newId(), Money.won(9_000));

        assertThat(queries.outstandingOf(customer)).extracting(r -> r.id()).containsExactly(march, april);
        assertThat(queries.outstandingTotal(subscription)).isEqualTo(Money.won(3_000));
        assertThat(queries.findByCycle(paidCycle)).get().extracting(r -> r.id()).isEqualTo(zero);
        assertThat(queries.findByCycle(CycleId.newId())).isEmpty();
        assertThatThrownBy(() -> queries.get(ReceivableId.newId())).satisfies(is(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> queries.balanceAsOf(ReceivableId.newId(), MAR_2, clock.instant())).satisfies(is(ErrorCode.NOT_FOUND));
    }

    private Movement change(ReceivableId id, MovementKind kind, long amount, LocalDate occurredOn, Movement original) {
        return switch (kind) {
            case ALLOCATE -> scenario.allocate(customer, id, amount, occurredOn);
            case UNALLOCATE -> scenario.unallocate(customer, id, amount, original.allocationId());
            case WRITE_OFF -> scenario.writeOff(customer, id, amount);
            case ADD_CHARGE, CREDIT -> scenario.principal(customer, id, kind, amount, occurredOn);
            default -> scenario.reverse(customer, id, kind, amount, original.id());
        };
    }

    private void extend(ReceivableId id, LocalDate dueDate) {
        scenario.run(customer, null, context -> {
            ledger.extendDueDate(context, id, dueDate);
            return null;
        });
    }

    /** 저장된 금액을 쓰지 않고 기록에서 다시 계산해 비교한다. */
    private void assertLedgerMatches(ReceivableId id) {
        var saved = queries.get(id);
        long p = 0;
        long a = 0;
        long w = 0;
        for (Movement row : queries.movements(id)) {
            long amount = row.amount().amount();
            switch (row.kind().part()) {
                case PRINCIPAL -> p += amount;
                case ALLOCATED -> a -= amount;
                case WRITTEN_OFF -> w -= amount;
            }
            assertThat(row.balanceAfter().amount()).isEqualTo(p - a - w);
        }
        assertThat(saved.observedState()).isEqualTo("P=" + p + ",A=" + a + ",W=" + w);
        assertThat(saved.balance().amount()).isEqualTo(p - a - w);
    }

    private void dispute(CustomerId locked, ReceivableId id, boolean disputed) {
        scenario.run(locked, null, context -> {
            ledger.setDisputed(context, id, disputed);
            return null;
        });
    }

    private long lastEventAmount() {
        return jdbc.sql("SELECT (payload ->> 'amountMinor')::bigint FROM outbox_events WHERE type LIKE 'RECEIVABLE_%' ORDER BY ctid DESC LIMIT 1")
                .query(Long.class).single();
    }

    private List<String> events() {
        return jdbc.sql("""
                SELECT type || ':' || coalesce(payload ->> 'closureReason', '') FROM outbox_events
                WHERE type IN ('RECEIVABLE_SETTLED', 'RECEIVABLE_REOPENED') ORDER BY ctid""").query(String.class).list();
    }

    private static Instant endOf(LocalDate date) {
        return date.atTime(LocalTime.MAX).atZone(BusinessTime.ZONE).toInstant();
    }

    private void awaitLockWait() {
        for (int i = 0; i < 300; i++) {
            if (jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() > 0) {
                return;
            }
            pause(10);
        }
        throw new AssertionError("락을 기다리는 처리가 없다");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(4, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private interface Task<T> {
        T run(int index);
    }

    private static <T> List<T> inParallel(int threads, Task<T> task) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = IntStream.range(0, threads)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> task.run(i), pool)).toList();
            var results = new ArrayList<T>();
            for (var future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
