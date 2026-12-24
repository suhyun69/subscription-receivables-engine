package com.example.subscription.subscription;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import java.util.function.Supplier;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * FakePorts에 없는 포트를 대신한다. 실제 빈이 있으면 등록하지 않는다. 실제 구현처럼 DB를 읽고 쓰므로
 * 테스트는 저장된 결과로 확인하면 된다.
 */
@TestConfiguration(proxyBeanMethods = false)
class MissingPorts {

    @Bean
    static BeanDefinitionRegistryPostProcessor registerMissingPorts() {
        return new BeanDefinitionRegistryPostProcessor() {
            @Override
            public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
                var beans = (ConfigurableListableBeanFactory) registry;
                register(registry, beans, BillingCommands.class, () -> billingCommands(beans.getBean(JdbcClient.class)));
                register(registry, beans, ReceivableQueries.class, () -> receivableQueries(beans.getBean(JdbcClient.class)));
            }
        };
    }

    private static <T> void register(BeanDefinitionRegistry registry, ConfigurableListableBeanFactory beans, Class<T> type,
            Supplier<T> supplier) {
        if (beans.getBeanNamesForType(type, true, false).length == 0) {
            registry.registerBeanDefinition("missing" + type.getSimpleName(), new RootBeanDefinition(type, supplier));
        }
    }

    private static BillingCommands billingCommands(JdbcClient jdbc) {
        return Mockito.mock(BillingCommands.class, call -> {
            if (!call.getMethod().getName().equals("recordPlanChange")) {
                throw new UnsupportedOperationException(call.getMethod().getName());
            }
            OperationContext context = call.getArgument(0);
            ChangeId change = call.getArgument(1);
            Money amount = call.getArgument(3);
            jdbc.sql("INSERT INTO plan_change_settlements VALUES (?, ?, ?, NULL, ?)")
                    .params(change.value(), call.getArgument(2).toString(), amount.amount(), context.id().value()).update();
            return null;
        });
    }

    private static ReceivableQueries receivableQueries(JdbcClient jdbc) {
        return Mockito.mock(ReceivableQueries.class, call -> switch (call.getMethod().getName()) {
            case "findByCycle" -> jdbc.sql("SELECT * FROM receivables WHERE cycle_id = ?")
                    .param(call.<CycleId>getArgument(0).value()).query(MissingPorts::receivable).optional();
            case "outstandingTotal" -> Money.won(jdbc.sql(
                            "SELECT coalesce(sum(balance), 0)::bigint FROM receivables WHERE subscription_id = ?")
                    .param(call.<SubscriptionId>getArgument(0).value()).query(Long.class).single());
            default -> throw new UnsupportedOperationException(call.getMethod().getName());
        });
    }

    private static Receivable receivable(ResultSet row, int number) throws SQLException {
        return new Receivable(new ReceivableId(row.getObject("id", UUID.class)), new CycleId(row.getObject("cycle_id", UUID.class)),
                new SubscriptionId(row.getObject("subscription_id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), row.getObject("due_date", LocalDate.class),
                row.getBoolean("zero_charge"), row.getBoolean("disputed"), Money.won(row.getLong("principal")),
                Money.won(row.getLong("allocated")), Money.won(row.getLong("written_off")), Money.won(row.getLong("balance")));
    }
}
