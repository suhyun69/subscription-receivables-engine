package com.example.subscription.integration.inbox;

import java.util.Optional;

import org.springframework.http.HttpHeaders;
import tools.jackson.databind.JsonNode;

/**
 * 외부 시스템 하나의 웹훅 서명 확인. 서명 방식이 정해지면 빈으로 구현한다. 구현이 없는 곳에서 온 웹훅은 받지 않는다.
 * 비밀 값은 설정에서 받는다.
 */
public interface WebhookVerifier {

    /** 보낸 곳의 코드. 주소의 {@code /webhooks/pg/{provider}}와 저장되는 {@code source}가 된다. */
    String source();

    /**
     * 받은 그대로의 본문으로 서명과 보낸 시각의 허용 범위를 확인한다.
     *
     * @return 확인하지 못했으면 비어 있다
     */
    Optional<VerifiedMessage> verify(HttpHeaders headers, byte[] body);

    /**
     * @param eventId 보낸 곳이 붙인 번호. 다시 보내도 같다
     * @param payload 저장할 내용. 다시 보낼 때마다 바뀌는 값(전송 시각 등)과 카드 정보는 뺀다
     */
    record VerifiedMessage(String eventId, JsonNode payload) {
    }
}
