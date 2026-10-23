package dev.loyalty.platform.infrastructure.outbox.config;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxInspection;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxRepository;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxWriter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableConfigurationProperties(OutboxDispatchProperties.class)
public class OutboxConfiguration {

    @Bean
    OutboxWriter outboxWriter(JdbcClient jdbc, ObjectMapper json) {
        return new JdbcOutboxWriter(jdbc, json);
    }

    @Bean
    JdbcOutboxRepository outboxRepository(JdbcClient jdbc, PlatformTransactionManager transactions, ObjectMapper json) {
        return new JdbcOutboxRepository(jdbc, writeTransactions(transactions), json);
    }

    @Bean
    JdbcOutboxInspection outboxInspection(JdbcClient jdbc, PlatformTransactionManager transactions) {
        TransactionTemplate read = new TransactionTemplate(transactions);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        read.setReadOnly(true);
        return new JdbcOutboxInspection(jdbc, read);
    }

    @Bean
    OutboxSettingsCheck outboxSettingsCheck(OutboxDispatchProperties properties, Environment environment) {
        properties.validate(environment);
        return new OutboxSettingsCheck();
    }

    static final class OutboxSettingsCheck {
    }

    static TransactionTemplate writeTransactions(PlatformTransactionManager transactions) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}
