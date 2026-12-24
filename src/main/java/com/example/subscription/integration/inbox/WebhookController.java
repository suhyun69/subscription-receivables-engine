package com.example.subscription.integration.inbox;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 결제사의 웹훅. 로그인 없이 열려 있으므로 서명을 확인한 것만 저장한다. 저장이 끝난 뒤에만 성공으로 응답해
 * 저장하지 못한 메시지는 결제사가 다시 보내게 한다.
 */
@RestController
class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    /** 서명을 확인하기 전에 읽는 크기의 한도. */
    static final int MAX_BODY_BYTES = 1024 * 1024;

    private final Map<String, WebhookVerifier> verifiers;
    private final Inbox inbox;

    WebhookController(List<WebhookVerifier> verifiers, Inbox inbox) {
        this.verifiers = verifiers.stream().collect(Collectors.toUnmodifiableMap(WebhookVerifier::source, Function.identity()));
        this.inbox = inbox;
    }

    @PostMapping("/webhooks/pg/{provider}")
    void receive(@PathVariable String provider, @RequestHeader HttpHeaders headers, InputStream request) throws IOException {
        byte[] body = request.readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "본문이 너무 크다");
        }
        WebhookVerifier verifier = verifiers.get(provider);
        var message = verifier == null ? null : verifier.verify(headers, body).orElse(null);
        if (message == null) {
            log.warn("서명을 확인하지 못한 웹훅을 거부했다. 확인 방법이 {}", verifier == null ? "없는 곳이다" : "있는 곳이다: " + verifier.source());
            throw new BusinessException(ErrorCode.FORBIDDEN, "서명을 확인할 수 없다");
        }
        inbox.receive(verifier.source(), message);
    }
}
