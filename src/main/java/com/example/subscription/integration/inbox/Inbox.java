package com.example.subscription.integration.inbox;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.SqlTime;
import com.example.subscription.integration.FailureReason;
import com.example.subscription.integration.application.port.InboxHandler;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.integration.inbox.WebhookVerifier.VerifiedMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 외부에서 받은 메시지. 먼저 저장하고, 처리는 나중에 맡은 모듈의 {@link InboxHandler}가 한다.
 *
 * <p>같은 메시지가 여러 번, 순서가 바뀌어 올 수 있다. 저장은 번호마다 한 번이지만 처리는 여러 번 불릴 수 있으므로
 * 같은 결과를 두 번 반영하지 않는 일은 맡은 모듈이 한다.
 */
@Component
public class Inbox {

    private static final Logger log = LoggerFactory.getLogger(Inbox.class);

    private static final int BATCH_SIZE = 100;
    private static final int PAGE_SIZE = 100;

    private final JdbcClient jdbc;
    private final BusinessTime time;
    private final JsonMapper json;
    private final JsonMapper canonicalJson;
    private final List<InboxHandler> handlers;

    Inbox(JdbcClient jdbc, BusinessTime time, JsonMapper json, List<InboxHandler> handlers) {
        this.jdbc = jdbc;
        this.time = time;
        this.json = json;
        this.canonicalJson = json.rebuild().enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();
        this.handlers = handlers;
    }

    enum Received { NEW, REPEATED, CONFLICTING }

    /**
     * 서명을 확인한 메시지를 저장한다. 같은 번호에 내용이 다르면 처음 받은 내용을 두고 사람이 보게 한다.
     * 아직 처리하지 않았으면 처리하지 않는다.
     */
    Received receive(String source, VerifiedMessage message) {
        String payload = json.writeValueAsString(message.payload());
        String hash = hash(message);
        int inserted = jdbc.sql("""
                INSERT INTO inbox_events (source, event_id, payload, payload_hash, received_at)
                VALUES (?, ?, ?::jsonb, ?, ?) ON CONFLICT (source, event_id) DO NOTHING""")
                .params(source, message.eventId(), payload, hash, SqlTime.toSql(time.now())).update();
        if (inserted == 1) {
            return Received.NEW;
        }
        int conflicting = jdbc.sql("""
                UPDATE inbox_events SET status = 'NEEDS_REVIEW', last_error = ?
                WHERE source = ? AND event_id = ? AND payload_hash <> ?""")
                .params("같은 번호로 다른 내용이 왔다. 나중 내용의 해시: " + hash, source, message.eventId(), hash).update();
        if (conflicting == 0) {
            return Received.REPEATED;
        }
        log.warn("같은 번호로 다른 내용의 웹훅이 왔다: {} {}", source, message.eventId());
        return Received.CONFLICTING;
    }

    private record Pending(String source, String eventId, int attempts) {
    }

    /**
     * 처리할 때가 된 메시지를 한 번씩 처리한다. n번 시도한 메시지는 받은 때부터 2^n - 1분 뒤에 다시 처리한다.
     * 그래서 갓 받은 메시지는 처리하던 프로세스가 죽어도 1분 뒤에 다른 프로세스가 이어받는다.
     */
    @Scheduled(fixedDelay = 5_000)
    public void processReceived() {
        List<Pending> due = jdbc.sql("""
                SELECT source, event_id, attempts FROM inbox_events
                WHERE status = 'RECEIVED'
                  AND received_at + interval '1 minute' * (power(2, least(attempts, 20)) - 1) <= ?
                ORDER BY attempts, received_at, event_id LIMIT ?""")
                .params(SqlTime.toSql(time.now()), BATCH_SIZE).query(Pending.class).list();
        due.forEach(this::process);
    }

    private void process(Pending pending) {
        // 그사이 다른 프로세스가 시작했으면 시도 횟수가 달라 건너뛴다.
        var claimed = jdbc.sql("""
                UPDATE inbox_events SET attempts = attempts + 1
                WHERE source = ? AND event_id = ? AND status = 'RECEIVED' AND attempts = ?
                RETURNING payload::text AS payload, received_at""")
                .params(pending.source(), pending.eventId(), pending.attempts())
                .query((row, number) -> new InboxMessage(pending.source(), pending.eventId(),
                        json.readTree(row.getString("payload")), SqlTime.get(row, "received_at"))).optional();
        claimed.ifPresent(this::handle);
    }

    private void handle(InboxMessage message) {
        try {
            var handler = handlers.stream().filter(candidate -> candidate.supports(message)).findFirst();
            if (handler.isEmpty()) {
                finish(message, InboxStatus.NEEDS_REVIEW, "처리할 모듈이 없는 메시지다");
                return;
            }
            switch (handler.get().handle(message)) {
                case PROCESSED -> finish(message, InboxStatus.PROCESSED, null);
                case NEEDS_REVIEW -> finish(message, InboxStatus.NEEDS_REVIEW, "맡은 모듈이 확인을 요청했다");
            }
        } catch (RuntimeException e) {
            log.warn("받은 메시지를 처리하지 못했다: {} {}", message.source(), message.eventId(), e);
            jdbc.sql("UPDATE inbox_events SET last_error = ? WHERE source = ? AND event_id = ? AND status = 'RECEIVED'")
                    .params(FailureReason.of(e), message.source(), message.eventId()).update();
        }
    }

    /** 처리하는 동안 다른 내용이 와서 확인 대상이 됐으면 그대로 둔다. */
    private void finish(InboxMessage message, InboxStatus status, String reason) {
        jdbc.sql("""
                UPDATE inbox_events SET status = ?, last_error = ?, processed_at = ?
                WHERE source = ? AND event_id = ? AND status = 'RECEIVED'""")
                .params(status.name(), reason, SqlTime.toSql(time.now()), message.source(), message.eventId()).update();
    }

    /** 오래된 것부터 돌려준다. */
    List<InboxEntry> findByStatus(InboxStatus status) {
        return jdbc.sql("SELECT * FROM inbox_events WHERE status = ? ORDER BY received_at, source, event_id LIMIT ?")
                .params(status.name(), PAGE_SIZE)
                .query((row, number) -> new InboxEntry(row.getString("source"), row.getString("event_id"),
                        InboxStatus.valueOf(row.getString("status")), row.getInt("attempts"), row.getString("last_error"),
                        SqlTime.get(row, "received_at"), SqlTime.get(row, "processed_at"))).list();
    }

    /** 키의 순서와 공백이 달라도 같은 내용이면 같은 값이다. */
    private String hash(VerifiedMessage message) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    canonicalJson.writeValueAsString(message.payload()).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
