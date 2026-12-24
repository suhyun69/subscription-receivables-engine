package com.example.subscription.integration.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 보낸 안내의 내용과 시점. 추가만 한다. */
@Repository
class NotificationLog {

    private static final int PAGE_SIZE = 100;

    private final JdbcClient jdbc;

    NotificationLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 같은 안내를 두 번 보냈으면 먼저 저장한 것을 남긴다. 같은 이벤트의 안내는 내용이 같다. */
    void record(Notice notice, String channel, Instant sentAt) {
        jdbc.sql("""
                INSERT INTO notifications (id, event_id, customer_id, channel, template_version, content, sent_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING""")
                .params(UUID.randomUUID(), notice.eventId().value(), notice.customerId().value(), channel,
                        notice.templateVersion(), notice.content(), SqlTime.toSql(sentAt)).update();
    }

    /** 최근에 보낸 것부터 돌려준다. */
    List<SentNotice> findByCustomer(CustomerId customer) {
        return jdbc.sql("SELECT * FROM notifications WHERE customer_id = ? ORDER BY sent_at DESC, id LIMIT ?")
                .params(customer.value(), PAGE_SIZE)
                .query((row, number) -> new SentNotice(new EventId(row.getObject("event_id", UUID.class)), customer,
                        row.getString("channel"), row.getString("template_version"), row.getString("content"),
                        SqlTime.get(row, "sent_at"))).list();
    }
}
