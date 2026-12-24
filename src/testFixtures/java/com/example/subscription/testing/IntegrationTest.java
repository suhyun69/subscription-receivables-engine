package com.example.subscription.testing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.example.subscription.payment.adapter.pg.FakePaymentProvider;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

/**
 * 실제 PostgreSQL과 애플리케이션 전체를 쓰는 테스트. 테스트마다 DB를 비우고 시계를 처음으로 돌린다.
 * 주기 작업은 돌지 않으므로 필요한 작업을 직접 부른다. 외부 결제사만 가짜다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = IntegrationTest.Database.class)
@ExtendWith(IntegrationTest.Clean.class)
public @interface IntegrationTest {

    final class Database implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            TestPropertyValues.of(
                    "spring.datasource.url=" + TestPostgres.url(),
                    "spring.datasource.username=" + TestPostgres.APP_USER,
                    "spring.datasource.password=" + TestPostgres.APP_PASSWORD,
                    "spring.datasource.hikari.maximum-pool-size=20",
                    // 설정이 다른 컨텍스트가 함께 떠 있으므로, 쓰지 않는 연결까지 잡으면 PostgreSQL의 한도를 넘는다.
                    "spring.datasource.hikari.minimum-idle=2",
                    "spring.flyway.user=" + TestPostgres.ownerUser(),
                    "spring.flyway.password=" + TestPostgres.ownerPassword(),
                    "spring.flyway.placeholders.app_role=" + TestPostgres.APP_USER,
                    "receivables.recovery-epoch=0",
                    "receivables.payment-provider=fake",
                    "receivables.scheduling=false").applyTo(context);
            // 먼저 등록해 두면 운영용 시계가 만들어지지 않는다.
            context.getBeanFactory().registerSingleton("clock", new MutableClock());
        }
    }

    final class Clean implements BeforeEachCallback {

        @Override
        public void beforeEach(ExtensionContext context) throws Exception {
            var application = SpringExtension.getApplicationContext(context);
            TestPostgres.reset();
            application.getBean(MutableClock.class).reset();
            application.getBean(FakePaymentProvider.class).reset();
            application.getBeansOfType(Resettable.class).values().forEach(Resettable::reset);
        }
    }
}
