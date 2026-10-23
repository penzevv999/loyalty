package dev.loyalty.platform.infrastructure.outbox;

import dev.loyalty.platform.LoyaltyPlatformApplication;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransport;
import dev.loyalty.platform.infrastructure.outbox.config.OutboxDispatchProperties;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxDispatchService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxDispatchStartupIT {

    @Test
    void enabledWithoutTransportFailsFast() {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
            postgres.start();
            SpringApplication application = application();
            assertThatThrownBy(() -> application.run(args(postgres, true)))
                    .hasMessageContaining("OutboxTransport");
        }
    }

    @Test
    void productionContextKeepsDispatchDisabled() {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
            postgres.withUsername("loyalty");
            postgres.withPassword("review-valid-prod-secret");
            postgres.start();
            SpringApplication application = application();
            try (ConfigurableApplicationContext context = application.run(
                    "--spring.profiles.active=prod",
                    "--app.security.dev-credentials-enabled=false",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=review-valid-prod-secret",
                    "--spring.datasource.hikari.maximum-pool-size=4"
            )) {
                OutboxDispatchProperties properties = context.getBean(OutboxDispatchProperties.class);
                assertThat(properties.isEnabled()).isFalse();
                assertThat(context.getBeanNamesForType(OutboxDispatchService.class)).isEmpty();
                assertThat(context.getBeanNamesForType(OutboxTransport.class)).isEmpty();
            }
        }
    }

    @Test
    void enabledWithTestTransportStartsTheScheduler() {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
            postgres.start();
            SpringApplication application = application();
            application.addPrimarySources(java.util.List.of(TestTransportConfiguration.class));
            try (ConfigurableApplicationContext context = application.run(args(postgres, true))) {
                assertThat(context.getBean(OutboxDispatchService.class)).isNotNull();
                assertThat(context.getBeansOfType(SmartLifecycle.class).values())
                        .anyMatch(lifecycle -> lifecycle.getClass().getName().contains("OutboxDispatchLoop"));
            }
        }
    }

    private static SpringApplication application() {
        SpringApplication application = new SpringApplication(LoyaltyPlatformApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setRegisterShutdownHook(false);
        return application;
    }

    private static String[] args(PostgreSQLContainer postgres, boolean enabled) {
        return new String[] {
                "--spring.profiles.active=test",
                "--app.outbox.dispatch.enabled=" + enabled,
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.datasource.hikari.maximum-pool-size=4"
        };
    }

    @org.springframework.context.annotation.Configuration
    static class TestTransportConfiguration {
        @org.springframework.context.annotation.Bean
        OutboxTransport outboxTransport() {
            return message -> {
            };
        }
    }
}
