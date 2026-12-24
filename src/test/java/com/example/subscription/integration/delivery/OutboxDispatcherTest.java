package com.example.subscription.integration.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.integration.BusinessResults;
import com.example.subscription.integration.IntegrationFakes;
import com.example.subscription.integration.IntegrationFakes.FakeExternalSystem;
import com.example.subscription.integration.IntegrationFakes.FakeNotificationSender;
import com.example.subscription.integration.IntegrationFakes.ProcessDied;
import com.example.subscription.integration.notification.Notice;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import({IntegrationFakes.class, BusinessResults.class, LedgerScenario.class})
class OutboxDispatcherTest {

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    DeliveryStore store;
    @Autowired
    FakeExternalSystem external;
    @Autowired
    FakeNotificationSender notifications;
    @Autowired
    BusinessResults results;
    @Autowired
    LedgerScenario ledger;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    MutableClock clock;
    @Autowired
    BusinessTime time;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;

    @Test
    @TlaInvariant("R06.R06_04_EventuallyDelivered")
    void R06_04_저장된_결과를_저장된_순서대로_전달한다() {
        List<EventId> events = IntStream.range(0, 3).mapToObj(i -> receiptRecorded()).toList();

        dispatcher.sendToExternalSystem();

        assertThat(external.receivedIds()).isEqualTo(events);
        OutboxEvent first = external.received.getFirst();
        assertThat(first.type()).isEqualTo(EventType.RECEIPT_RECORDED);
        assertThat(first.customerId()).isEqualTo(customer);
        assertThat(first.payload().get("amountMinor").longValue()).isEqualTo(3_000);
        assertThat(external.received).extracting(OutboxEvent::position).isSorted();
        assertThat(delivery(events.getFirst()).status()).isEqualTo(DeliveryStatus.ACKED);
        assertThat(delivery(events.getFirst()).finishedAt()).isEqualTo(time.now());

        clock.advance(Duration.ofDays(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.received).hasSize(3);
    }

    /** 거래가 저장되기 전에는 다른 프로세스가 전달을 시도해도 나가지 않는다(R06_bad_sendfirst). */
    @Test
    @TlaInvariant("R06.R06_04_OnlySavedDelivered")
    void R06_04_저장되지_않은_결과는_전달하지_않는다() {
        assertThatThrownBy(() -> results.run(customer, context -> {
            context.publish(new DomainEvent(
                    EventType.RECEIPT_RECORDED, UUID.randomUUID(), Map.of("amountMinor", 3_000)));
            CompletableFuture.runAsync(dispatcher::sendToExternalSystem).orTimeout(10, TimeUnit.SECONDS).join();
            assertThat(external.received).isEmpty();
            throw new IllegalStateException("저장 실패");
        })).hasMessage("저장 실패");

        dispatcher.sendToExternalSystem();
        assertThat(external.received).isEmpty();
    }

    /** 명세의 DeliverAckLost. 보낼 것이 DB에 있으므로 죽어도 잃지 않는다(R06_bad_memoryqueue). */
    @Test
    @TlaInvariant("R06.R06_04_EventuallyDelivered")
    void R06_04_전달_직후_죽으면_임대가_끝난_뒤_같은_이벤트_번호로_다시_보낸다() {
        EventId event = receiptRecorded();
        external.afterReceive = received -> {
            throw new ProcessDied();
        };
        assertThatThrownBy(dispatcher::sendToExternalSystem).isInstanceOf(ProcessDied.class);
        external.afterReceive = received -> {
        };

        clock.advance(OutboxDispatcher.LEASE.minusSeconds(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.received).hasSize(1);

        clock.advance(Duration.ofSeconds(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(event, event);
        assertThat(external.received.get(1)).isEqualTo(external.received.get(0));
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.ACKED);
        assertThat(delivery(event).attempts()).isZero();
    }

    @Test
    @TlaInvariant({"R06.R06_04_EventuallyDelivered", "R06.R06_05_StaysListed"})
    void R06_05_실패하면_사유를_남기고_정한_간격으로_다시_보낸다() {
        EventId event = receiptRecorded();
        externalIsDown();

        dispatcher.sendToExternalSystem();
        assertThat(delivery(event)).satisfies(failed -> {
            assertThat(failed.status()).isEqualTo(DeliveryStatus.PENDING);
            assertThat(failed.attempts()).isEqualTo(1);
            assertThat(failed.lastError()).isEqualTo("응답 없음");
            assertThat(failed.nextAttemptAt()).isEqualTo(time.now().plus(OutboxDispatcher.RETRY_AFTER.getFirst()));
        });

        external.reset();
        clock.advance(OutboxDispatcher.RETRY_AFTER.getFirst().minusSeconds(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.received).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(event);
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.ACKED);
    }

    /** UAT-16의 전달 부분. 입금과 완납은 저장됐는데 외부 전달이 계속 실패한다(R06_bad_rollbackonfail, R06_bad_dropafterlimit). */
    @Test
    @TlaInvariant({"R06.R06_05_FailureKeepsAmount", "R06.R06_05_StaysListed"})
    void R06_05_다섯_번_실패하면_담당자_목록에_오르고_금액은_그대로다() {
        ReceivableId receivable = ledger.opened(customer, 10_000);
        results.pay(customer, receivable, 10_000);
        String amounts = results.amounts();
        long events = jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single();
        externalIsDown();
        notifications.beforeSend = () -> {
            throw new DeliveryFailedException("발송 거부");
        };

        dispatchUntilDead();

        assertThat(store.findByStatus(DeliveryStatus.DEAD, 100)).hasSize((int) events + 1)
                .allSatisfy(dead -> assertThat(dead.attempts()).isEqualTo(5));
        assertThat(store.findByAggregate(receivable.value(), 100)).filteredOn(d -> d.type() == EventType.RECEIVABLE_SETTLED)
                .extracting(Delivery::destination, Delivery::lastError)
                .containsExactlyInAnyOrder(
                        tuple(Destination.EXTERNAL_SYSTEM, "응답 없음"),
                        tuple(Destination.CUSTOMER_NOTIFICATION, "발송 거부"));
        assertThat(results.amounts()).isEqualTo(amounts);
        assertThat(receivables.get(receivable).state()).isEqualTo(CollectionState.PAID);

        // 담당자가 처리할 때까지 저절로 보내지도 사라지지도 않는다.
        external.reset();
        clock.advance(Duration.ofDays(30));
        dispatcher.sendToExternalSystem();
        assertThat(external.received).isEmpty();
        assertThat(store.findByStatus(DeliveryStatus.DEAD, 100)).hasSize((int) events + 1);
    }

    @Test
    void 한_건이_실패해도_다른_건과_다른_대상은_전달한다() {
        EventId bad = results.publish(customer, EventType.PAYMENT_SUCCEEDED, Map.of("amountMinor", 1_000));
        EventId good = receiptRecorded();
        external.beforeReceive = event -> {
            if (event.eventId().equals(bad)) {
                throw new IllegalStateException("token=secret");
            }
        };
        dispatcher.sendToExternalSystem();
        dispatcher.notifyCustomers();

        assertThat(external.receivedIds()).containsExactly(good);
        assertThat(notifications.sent).extracting(Notice::eventId).containsExactly(bad);
        // 예상하지 못한 예외의 메시지에는 비밀 값이 있을 수 있어 담당자에게 보이지 않는다.
        assertThat(delivery(bad).lastError()).contains("IllegalStateException").doesNotContain("secret");
    }

    @Test
    void 저장할_수_없는_글자나_긴_사유도_실패로_남는다() {
        EventId event = receiptRecorded();
        external.beforeReceive = received -> {
            throw new DeliveryFailedException("\0" + "가".repeat(10_000));
        };
        dispatcher.sendToExternalSystem();
        assertThat(delivery(event).attempts()).isEqualTo(1);
        assertThat(delivery(event).lastError()).hasSize(500);
    }

    @Test
    void 두_프로세스가_동시에_보내도_한_건은_한_번만_나간다() {
        List<EventId> events = IntStream.range(0, 40).mapToObj(i -> receiptRecorded()).toList();
        var workers = List.of(anotherProcess(), anotherProcess(), anotherProcess());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(workers.size())) {
            var runs = workers.stream().map(worker -> CompletableFuture.runAsync(() -> {
                await(start);
                worker.sendToExternalSystem();
            }, pool)).toList();
            start.countDown();
            runs.forEach(CompletableFuture::join);
        }
        assertThat(external.receivedIds()).containsExactlyInAnyOrderElementsOf(events);
    }

    /** 앞선 프로세스가 외부의 응답을 기다리는 동안 다른 연결의 프로세스가 전달을 시도한다. */
    @Test
    void 다른_프로세스가_보내고_있는_건은_가져가지_않는다() {
        EventId event = receiptRecorded();
        OutboxDispatcher other = anotherProcess();
        external.afterReceive = received -> CompletableFuture.runAsync(other::sendToExternalSystem)
                .orTimeout(10, TimeUnit.SECONDS).join();
        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(event);
    }

    /** 가져가는 UPDATE가 아직 저장되지 않은 순간. 기다리지 않고 다음 건으로 넘어간다. */
    @Test
    void 다른_연결이_잠근_건은_기다리지_않고_건너뛴다() throws Exception {
        EventId locked = receiptRecorded();
        EventId free = receiptRecorded();
        try (var connection = TestPostgres.connectAsApp()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("UPDATE deliveries SET leased_until = now() WHERE event_id = ?")) {
                statement.setObject(1, locked.value());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            CompletableFuture.runAsync(dispatcher::sendToExternalSystem).orTimeout(4, TimeUnit.SECONDS).join();
            assertThat(external.receivedIds()).containsExactly(free);
            connection.rollback();
        }
        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(free, locked);
    }

    /** 멈췄던 프로세스가 임대가 끝난 뒤에 깨어난다. */
    @Test
    void 임대를_잃은_프로세스의_실패는_뒤에_가져간_쪽의_결과를_덮지_않는다() {
        EventId event = receiptRecorded();
        var first = claim();
        clock.advance(OutboxDispatcher.LEASE);
        var second = claim();

        assertThat(store.fail(first, DeliveryStatus.DEAD, time.now(), "늦은 실패")).isFalse();
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(delivery(event).attempts()).isZero();

        store.acknowledge(second, time.now(), () -> {
        });
        assertThat(store.fail(first, DeliveryStatus.DEAD, time.now(), "늦은 실패")).isFalse();
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.ACKED);
    }

    @Test
    void 임대를_잃은_뒤에_확인된_성공은_완료로_남고_뒤늦은_실패가_되돌리지_못한다() {
        EventId event = receiptRecorded();
        var first = claim();
        clock.advance(OutboxDispatcher.LEASE);
        var second = claim();
        store.acknowledge(first, time.now(), () -> {
        });
        assertThat(store.fail(second, DeliveryStatus.PENDING, time.now(), "실패")).isFalse();
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.ACKED);
    }

    @Test
    void 보낼_곳이_연결되지_않았으면_횟수를_세지_않고_대기로_남긴다() {
        EventId event = receiptRecorded();
        var disconnected = new DeliveryChannel() {
            @Override
            public Destination destination() {
                return Destination.EXTERNAL_SYSTEM;
            }

            @Override
            public boolean available() {
                return false;
            }

            @Override
            public Runnable deliver(OutboxEvent ignored) {
                throw new AssertionError("보내면 안 된다");
            }
        };
        new OutboxDispatcher(store, time, List.of(disconnected)).sendToExternalSystem();
        assertThat(delivery(event).status()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(delivery(event).attempts()).isZero();
        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(event);
    }

    private void dispatchUntilDead() {
        for (int i = 0; i < OutboxDispatcher.MAX_TRIES; i++) {
            assertThat(store.findByStatus(DeliveryStatus.DEAD, 100)).isEmpty();
            dispatcher.sendToExternalSystem();
            dispatcher.notifyCustomers();
            clock.advance(Duration.ofHours(6));
        }
    }

    private void externalIsDown() {
        external.beforeReceive = event -> {
            throw new DeliveryFailedException("응답 없음");
        };
    }

    private EventId receiptRecorded() {
        return results.publish(customer, EventType.RECEIPT_RECORDED, Map.of("amountMinor", 3_000));
    }

    private Delivery delivery(EventId event) {
        return store.find(event, Destination.EXTERNAL_SYSTEM).orElseThrow();
    }

    private DeliveryStore.Lease claim() {
        return store.claim(Destination.EXTERNAL_SYSTEM, time.now(), time.now().plus(OutboxDispatcher.LEASE)).orElseThrow();
    }

    /** 연결을 함께 쓰지 않는 다른 작업 프로세스. */
    private OutboxDispatcher anotherProcess() {
        var source = new DriverManagerDataSource(TestPostgres.url(), TestPostgres.APP_USER, TestPostgres.APP_PASSWORD);
        var separate = new DeliveryStore(JdbcClient.create(source), new DataSourceTransactionManager(source), json);
        var channel = new DeliveryChannel() {
            @Override
            public Destination destination() {
                return Destination.EXTERNAL_SYSTEM;
            }

            @Override
            public boolean available() {
                return true;
            }

            @Override
            public Runnable deliver(OutboxEvent event) {
                external.send(event);
                return () -> {
                };
            }
        };
        return new OutboxDispatcher(separate, time, List.of(channel));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
