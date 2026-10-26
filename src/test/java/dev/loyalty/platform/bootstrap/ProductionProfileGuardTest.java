package dev.loyalty.platform.bootstrap;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import dev.loyalty.platform.LoyaltyPlatformApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionProfileGuardTest {

    @Test
    void prodCombinedWithLocalDoesNotStart() {
        assertRejected("Profile prod cannot be combined", "--spring.profiles.active=prod,local");
    }

    @Test
    void prodCombinedWithTestDoesNotStart() {
        assertRejected("Profile prod cannot be combined", "--spring.profiles.active=prod,test");
    }

    @Test
    void prodRejectsDevCredentials() {
        assertRejected(
                "Dev credentials are forbidden",
                "--spring.profiles.active=prod",
                "--app.security.dev-credentials-enabled=true",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=not-a-local-secret-value"
        );
    }

    @Test
    void prodRejectsLocalDatasourcePassword() {
        assertRejected(
                "must not be a local default",
                "--spring.profiles.active=prod",
                "--app.security.dev-credentials-enabled=false",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=change-me-local-only"
        );
    }

    @Test
    void prodRejectsHikariPasswordOverrideBeforeDataSourceStarts() {
        assertRejectedBeforeDataSource(
                "spring.datasource.hikari.password",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.datasource.hikari.password=test"
        );
    }

    @Test
    void prodRejectsHikariUsernameOverride() {
        assertRejectedBeforeDataSource(
                "spring.datasource.hikari.username",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.datasource.hikari.username=postgres"
        );
    }

    @Test
    void prodRejectsDriverLevelPasswordOverride() {
        assertRejectedBeforeDataSource(
                "spring.datasource.hikari.data-source-properties.password",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.datasource.hikari.data-source-properties.password=test"
        );
    }

    @Test
    void prodRejectsCredentialEmbeddedInJdbcUrl() {
        assertRejectedBeforeDataSource(
                "credentials in spring.datasource.url",
                "--spring.profiles.active=prod",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty?user=loyalty&password=test"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "spring.datasource.hikari.pass-word=test",
            "spring.datasource.hikari.pass_word=test",
            "spring.datasource.hikari.passWord=test"
    })
    void prodRejectsRelaxedHikariPassword(String property) {
        assertRejectedBeforeDataSource(
                "spring.datasource.hikari.password",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--" + property
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "spring.datasource.hikari.data-source-properties[password]=driver-bypass-secret",
            "spring.datasource.hikari.dataSourceProperties[password]=driver-bypass-secret"
    })
    void prodRejectsIndexedDriverPassword(String property) {
        assertRejectedBeforeDataSource(
                "spring.datasource.hikari.data-source-properties.password",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--" + property
        );
    }

    @Test
    void prodRejectsDriverPropertiesBlobFromEnvironmentVariable() {
        StandardEnvironment environment = canonicalProductionEnvironment();
        Map<String, Object> variables = new HashMap<>();
        variables.put("SPRING_DATASOURCE_HIKARI_DATASOURCEPROPERTIES", "password=driver-bypass-secret");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("review-env", variables));

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.hikari.data-source-properties")
                .hasMessageNotContaining("driver-bypass-secret");
    }

    @Test
    void prodRejectsValuelessPasswordParameterInJdbcUrl() {
        assertRejectedBeforeDataSource(
                "credentials in spring.datasource.url",
                "--spring.profiles.active=prod",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.datasource.url=jdbc:postgresql://localhost:5432/loyalty?password"
        );
    }

    @Test
    void prodRejectsHikariConfigurationFileBeforeDataSourceStarts() {
        System.setProperty(ProductionProfileGuard.HIKARI_CONFIGURATION_FILE, "/tmp/hikari-review.properties");
        try {
            assertRejectedBeforeDataSource(
                    "Hikari configurationFile",
                    "--spring.profiles.active=prod",
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                    "--spring.datasource.username=loyalty",
                    "--spring.datasource.password=review-nonlocal-placeholder"
            );
        } finally {
            System.clearProperty(ProductionProfileGuard.HIKARI_CONFIGURATION_FILE);
        }
    }

    @Test
    void prodRejectsSeparateFlywayUser() {
        assertRejectedBeforeDataSource(
                "spring.flyway.user",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.flyway.user=postgres"
        );
    }

    @Test
    void prodRejectsSeparateFlywayPassword() {
        assertRejectedBeforeDataSource(
                "spring.flyway.password",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/loyalty",
                "--spring.datasource.username=loyalty",
                "--spring.datasource.password=review-nonlocal-placeholder",
                "--spring.flyway.password=test"
        );
    }

    @Test
    void prodRejectsFlywayUrlWithoutCredentialsBeforeJdbcConnects() throws Exception {
        assertFlywayUrlArgumentsRejected(port -> new String[] {
                "--spring.flyway.url=" + jdbcUrl(port)
        });
    }

    @Test
    void prodRejectsFlywayUrlFromEnvironmentVariableBeforeJdbcConnects() throws Exception {
        assertFlywayUrlEnvironmentRejected(variables ->
                variables.put("SPRING_FLYWAY_URL", variables.get("SPRING_DATASOURCE_URL")));
    }

    @Test
    void prodRejectsFlywayUrlFromApplicationJsonBeforeJdbcConnects() throws Exception {
        assertFlywayUrlEnvironmentRejected(variables -> variables.put(
                "SPRING_APPLICATION_JSON",
                "{\"spring.flyway.url\":\"" + variables.get("SPRING_DATASOURCE_URL") + "\"}"
        ));
    }

    @Test
    void prodRejectsFlywayUrlCombinedWithUserAndPasswordBeforeJdbcConnects() throws Exception {
        assertFlywayUrlArgumentsRejected(port -> new String[] {
                "--spring.flyway.url=" + jdbcUrl(port),
                "--spring.flyway.user=postgres",
                "--spring.flyway.password=test"
        });
    }

    @Test
    void prodRejectsHikariPasswordFromEnvironmentVariable() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("prod");
        Map<String, Object> variables = new HashMap<>();
        variables.put("SPRING_DATASOURCE_PASSWORD", "review-nonlocal-placeholder");
        variables.put("SPRING_DATASOURCE_HIKARI_PASSWORD", "test");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("review-env", variables));

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.hikari.password")
                .hasMessageNotContaining("review-nonlocal-placeholder");
    }

    @Test
    void prodAllowsWebChannelWhenTheCardUsesCustomerAuthentication() {
        MockEnvironment environment = closedProductionEnvironment();
        environment.setProperty("loyalty.channels.web.enabled", "true");
        environment.setProperty("loyalty.customer.registration.enabled", "true");
        environment.setProperty("loyalty.customer.phone-key", "IiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiI=");

        assertThatCode(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .doesNotThrowAnyException();
    }

    @Test
    void prodRejectsSmsOtpWithoutVerifier() {
        MockEnvironment environment = closedProductionEnvironment();
        environment.setProperty("loyalty.customer.registration.sms-otp.enabled", "true");

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SMS OTP");
    }

    @Test
    void prodRejectsLocalCustomerPhoneKey() {
        MockEnvironment environment = closedProductionEnvironment();
        environment.setProperty("loyalty.customer.phone-key", "ERERERERERERERERERERERERERERERERERERERERERE=");

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("phone key");
    }

    @Test
    void prodRejectsExternalWalletChannel() {
        MockEnvironment environment = closedProductionEnvironment();
        environment.setProperty("loyalty.channels.external-wallet.enabled", "true");

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("External wallet");
    }

    @Test
    void prodRejectsWebCardDemoSubject() {
        MockEnvironment environment = closedProductionEnvironment();
        environment.setProperty("loyalty.channels.web.subject.organization-id", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1");
        environment.setProperty("loyalty.channels.web.subject.membership-id", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2");

        assertThatThrownBy(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("demo subject");
    }

    @Test
    void validProductionPropertiesPassTheGuard() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        environment.setProperty("spring.datasource.url", "jdbc:postgresql://db.internal:5432/loyalty");
        environment.setProperty("spring.datasource.username", "loyalty");
        environment.setProperty("spring.datasource.password", "review-nonlocal-placeholder");
        environment.setProperty("app.security.dev-credentials-enabled", "false");
        environment.setProperty("spring.datasource.hikari.maximum-pool-size", "4");
        environment.setProperty("spring.flyway.locations", "classpath:db/migration");
        environment.setProperty("spring.flyway.baseline-on-migrate", "false");

        assertThatCode(() -> ProductionProfileGuard.rejectUnsafeProduction(environment))
                .doesNotThrowAnyException();
    }

    private static MockEnvironment closedProductionEnvironment() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        environment.setProperty("spring.datasource.url", "jdbc:postgresql://db.internal:5432/loyalty");
        environment.setProperty("spring.datasource.username", "loyalty");
        environment.setProperty("spring.datasource.password", "review-nonlocal-placeholder");
        environment.setProperty("app.security.dev-credentials-enabled", "false");
        environment.setProperty("loyalty.channels.web.enabled", "false");
        environment.setProperty("loyalty.channels.external-wallet.enabled", "false");
        return environment;
    }

    private static StandardEnvironment canonicalProductionEnvironment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("prod");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "canonical-review-env",
                canonicalVariables()
        ));
        return environment;
    }

    private static Map<String, Object> canonicalVariables() {
        Map<String, Object> variables = new HashMap<>();
        variables.put("SPRING_DATASOURCE_URL", "jdbc:postgresql://db.internal:5432/loyalty");
        variables.put("SPRING_DATASOURCE_USERNAME", "loyalty");
        variables.put("SPRING_DATASOURCE_PASSWORD", "review-nonlocal-placeholder");
        return variables;
    }

    private static void assertRejected(String messagePart, String... args) {
        assertThatThrownBy(() -> start(args))
                .satisfies(thrown -> assertThat(messages(thrown)).contains(messagePart));
    }

    private static void assertRejectedBeforeDataSource(String messagePart, String... args) {
        assertThatThrownBy(() -> start(args))
                .satisfies(thrown -> {
                    String text = messages(thrown);
                    assertThat(text).contains(messagePart);
                    assertNoConnectionAttempt(text);
                });
    }

    private static void assertFlywayUrlArgumentsRejected(PortArguments arguments) throws Exception {
        assertFlywayUrlRejectedWithoutConnection(arguments, null);
    }

    private static void assertFlywayUrlEnvironmentRejected(Consumer<Map<String, Object>> environment) throws Exception {
        assertFlywayUrlRejectedWithoutConnection(null, environment);
    }

    private static void assertFlywayUrlRejectedWithoutConnection(
            PortArguments arguments,
            Consumer<Map<String, Object>> environment) throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setSoTimeout(500);
            if (arguments != null) {
                assertRejectedBeforeDataSource(
                        "spring.flyway.url",
                        canonicalArguments(socket.getLocalPort(), arguments.arguments(socket.getLocalPort()))
                );
            } else {
                StandardEnvironment standardEnvironment = new StandardEnvironment();
                standardEnvironment.setActiveProfiles("prod");
                Map<String, Object> variables = canonicalVariables(socket.getLocalPort());
                environment.accept(variables);
                standardEnvironment.getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("review-env", variables));
                ConfigurableApplicationContext context = null;
                try {
                    context = new SpringApplicationBuilder(LoyaltyPlatformApplication.class)
                            .web(WebApplicationType.NONE)
                            .environment(standardEnvironment)
                            .run();
                    throw new AssertionError("Production started with a separate Flyway URL");
                } catch (AssertionError ex) {
                    throw ex;
                } catch (RuntimeException ex) {
                    String text = messages(ex);
                    assertThat(text).contains("spring.flyway.url");
                    assertNoConnectionAttempt(text);
                } finally {
                    if (context != null) {
                        context.close();
                    }
                }
            }
            assertThatThrownBy(socket::accept).isInstanceOf(SocketTimeoutException.class);
        }
    }

    private interface PortArguments {
        String[] arguments(int port);
    }

    private static String[] canonicalArguments(int port, String... extra) {
        String url = jdbcUrl(port);
        String[] args = new String[4 + extra.length];
        args[0] = "--spring.profiles.active=prod";
        args[1] = "--spring.datasource.url=" + url;
        args[2] = "--spring.datasource.username=review_user";
        args[3] = "--spring.datasource.password=review-canonical-fake-72a";
        System.arraycopy(extra, 0, args, 4, extra.length);
        return args;
    }

    private static Map<String, Object> canonicalVariables(int port) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("SPRING_PROFILES_ACTIVE", "prod");
        variables.put("SPRING_DATASOURCE_URL", jdbcUrl(port));
        variables.put("SPRING_DATASOURCE_USERNAME", "review_user");
        variables.put("SPRING_DATASOURCE_PASSWORD", "review-canonical-fake-72a");
        return variables;
    }

    private static String jdbcUrl(int port) {
        return "jdbc:postgresql://127.0.0.1:" + port + "/loyalty";
    }

    private static void assertNoConnectionAttempt(String text) {
        assertThat(text).doesNotContain("Unable to obtain connection");
        assertThat(text).doesNotContain("PSQLException");
        assertThat(text).doesNotContain("HikariPool");
        assertThat(text).doesNotContain("review-nonlocal-placeholder");
        assertThat(text).doesNotContain("review-canonical-fake-72a");
        assertThat(text).doesNotContain("jdbc:postgresql");
    }

    private static void start(String... args) {
        SpringApplication application = new SpringApplication(LoyaltyPlatformApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.run(args);
    }

    private static String messages(Throwable thrown) {
        StringBuilder builder = new StringBuilder();
        Throwable current = thrown;
        while (current != null) {
            if (current.getMessage() != null) {
                builder.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return builder.toString();
    }
}
