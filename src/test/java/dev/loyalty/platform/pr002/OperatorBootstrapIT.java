package dev.loyalty.platform.pr002;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.loyalty.platform.LoyaltyPlatformApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class OperatorBootstrapIT {

    @Test
    void platformAdminIsCreatedOnlyByTheArmedOperatorCommand() throws Exception {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
            postgres.withUsername("loyalty");
            postgres.withPassword("review-valid-prod-secret");
            postgres.start();
            String[] datasource = new String[] {
                    "--spring.profiles.active=prod",
                    "--app.security.dev-credentials-enabled=false",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=loyalty",
                    "--spring.datasource.password=review-valid-prod-secret",
                    "--app.operator.bootstrap-platform-admin=true"
            };
            SpringApplication application = new SpringApplication(LoyaltyPlatformApplication.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            try (ConfigurableApplicationContext context = application.run(datasource)) {
                assertThat(context.getBean(JdbcTemplate.class).queryForObject(
                        "select count(*) from identity.platform_role", Integer.class)).isZero();
            }

            assertThat(runBootstrap(postgres, false).exitCode()).isEqualTo(2);
            Command first = runBootstrap(postgres, true);
            assertThat(first.exitCode()).isEqualTo(0);
            assertThat(first.output()).doesNotContain("review-operator-admin-password");
            Command second = runBootstrap(postgres, true);
            assertThat(second.exitCode()).isEqualTo(1);
            try (ConfigurableApplicationContext context = application.run(
                    "--spring.profiles.active=prod",
                    "--app.security.dev-credentials-enabled=false",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=loyalty",
                    "--spring.datasource.password=review-valid-prod-secret")) {
                assertThat(context.getBean(JdbcTemplate.class).queryForObject(
                        "select count(*) from identity.platform_role where status = 'ACTIVE'", Integer.class)).isEqualTo(1);
            }
        }
    }

    private static Command runBootstrap(PostgreSQLContainer postgres, boolean armed) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(ProcessHandle.current().info().command().orElse("java"));
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("dev.loyalty.platform.identity.operator.OperatorBootstrapMain");
        command.add("--spring.profiles.active=prod");
        command.add("--app.security.dev-credentials-enabled=false");
        command.add("--spring.datasource.url=" + postgres.getJdbcUrl());
        command.add("--spring.datasource.username=loyalty");
        command.add("--spring.datasource.password=review-valid-prod-secret");
        if (armed) {
            command.add("--app.operator.bootstrap-platform-admin=true");
        }
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("APP_OPERATOR_BOOTSTRAP_USERNAME", "platform.admin");
        builder.environment().put("APP_OPERATOR_BOOTSTRAP_PASSWORD", "review-operator-admin-password");
        Process started = builder.start();
        String output;
        try (InputStream stream = started.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        int exit = started.waitFor();
        return new Command(exit, output);
    }

    private record Command(int exitCode, String output) {
    }
}
