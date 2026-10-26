package dev.loyalty.platform.webcard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Inserts the synthetic cafe used by {@link LocalDemoCardAccess}. It does not copy
 * an arbitrary YAML membership and it does not run outside local demo mode.
 */
@Component
@Profile("local")
public class LocalDemoCardSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LocalDemoCardSeeder.class);

    private final Environment environment;
    private final LoyaltyChannelProperties channels;
    private final JdbcTemplate jdbc;

    public LocalDemoCardSeeder(
            Environment environment, LoyaltyChannelProperties channels, JdbcTemplate jdbc) {
        this.environment = environment;
        this.channels = channels;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!LocalDemoCardAccess.demoConfigured(environment, channels)) {
            return;
        }
        LocalDemoFixture.insertIfAbsent(jdbc);
        log.info("Local demo loyalty card is ready");
    }
}
