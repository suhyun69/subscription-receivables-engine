package com.example.subscription.finance.externalgate;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param recoveryEpoch 백업에서 복원할 때마다 사람이 올리는 번호. 빠뜨리면 시작하지 않는다
 */
@ConfigurationProperties("receivables")
record RecoveryProperties(Long recoveryEpoch) {

    RecoveryProperties {
        if (recoveryEpoch == null || recoveryEpoch < 0) {
            throw new IllegalArgumentException("receivables.recovery-epoch에 0 이상의 복구 번호를 정해야 한다");
        }
    }
}
