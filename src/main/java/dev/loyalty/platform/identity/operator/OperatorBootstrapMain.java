package dev.loyalty.platform.identity.operator;

import java.util.Arrays;

import dev.loyalty.platform.LoyaltyPlatformApplication;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

public final class OperatorBootstrapMain {

    private static final java.util.concurrent.atomic.AtomicBoolean ARMED = new java.util.concurrent.atomic.AtomicBoolean(false);

    private OperatorBootstrapMain() {
    }

    public static boolean isArmed() {
        return ARMED.get();
    }

    public static void main(String[] args) {
        System.exit(execute(args));
    }

    public static int execute(String[] args) {
        boolean requested = Arrays.stream(args).anyMatch(arg ->
                "--app.operator.bootstrap-platform-admin=true".equals(arg)
                        || "--app.operator.bootstrap-platform-admin".equals(arg));
        if (!requested) {
            return 2;
        }
        SpringApplication application = new SpringApplication(LoyaltyPlatformApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setAdditionalProfiles("prod");
        ARMED.set(true);
        try (ConfigurableApplicationContext context = application.run(args)) {
            context.getBean(PlatformAdminBootstrap.class).bootstrap();
            return 0;
        } catch (RuntimeException ex) {
            return 1;
        } finally {
            ARMED.set(false);
        }
    }

    public static DomainFailure missingSecrets() {
        return DomainFailure.of(422, "VALIDATION_ERROR", "Operator bootstrap secrets are missing");
    }
}
