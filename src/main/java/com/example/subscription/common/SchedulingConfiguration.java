package com.example.subscription.common;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 주기 작업을 켠다. 청구 확정, 결제와 환불, 외부 전달이 모두 주기 작업으로 돈다. 테스트는 이것을 끄고 필요한 작업만 직접
 * 부른다.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "receivables.scheduling", havingValue = "true", matchIfMissing = true)
class SchedulingConfiguration {
}
