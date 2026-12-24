package com.example.subscription.catalog.application;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 정책 설정의 JSON. 정해진 항목이 빠지거나 모르는 항목이 있거나 값이 범위를 벗어나면 거부한다(Q31). */
@Component
class PolicyConfig {

    private final JsonMapper json;

    PolicyConfig(JsonMapper json) {
        this.json = json.rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .build();
    }

    <T> T read(String stored, Class<T> type) {
        return json.readValue(stored, type);
    }

    /** 확인한 값을 저장할 형태로 돌려준다. */
    String validated(PolicyFamily family, JsonNode config) {
        if (config == null || !config.isObject()) {
            throw invalid(null);
        }
        for (var component : family.configType().getRecordComponents()) {
            // 비워 둘 수 있는 값도 빠뜨린 것이 아님을 알 수 있게 null로 적게 한다.
            if (!config.has(component.getName())) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "정책 설정에 항목이 없다: " + component.getName());
            }
        }
        try {
            return json.writeValueAsString(json.treeToValue(config, family.configType()));
        } catch (JacksonException e) {
            throw invalid(e);
        }
    }

    private static BusinessException invalid(Exception cause) {
        var invalid = new BusinessException(ErrorCode.INVALID_REQUEST, "정책 설정의 항목이나 값이 올바르지 않다");
        if (cause != null) {
            invalid.initCause(cause);
        }
        return invalid;
    }
}
