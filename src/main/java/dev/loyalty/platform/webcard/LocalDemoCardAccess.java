package dev.loyalty.platform.webcard;

import java.util.Optional;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Opens the card only for the synthetic local fixture. Any other profile, including
 * a mix with review, test, or prod, and any YAML membership that is not that fixture,
 * stays closed. This bean is not part of the staff security chain.
 */
public final class LocalDemoCardAccess implements CustomerCardAccess {

    private final Environment environment;
    private final LoyaltyChannelProperties channels;
    private final JdbcTemplate jdbc;

    public LocalDemoCardAccess(
            Environment environment, LoyaltyChannelProperties channels, JdbcTemplate jdbc) {
        this.environment = environment;
        this.channels = channels;
        this.jdbc = jdbc;
    }

    static boolean demoConfigured(Environment environment, LoyaltyChannelProperties channels) {
        if (!environment.matchesProfiles("local")
                || environment.matchesProfiles("prod")
                || environment.matchesProfiles("review")
                || environment.matchesProfiles("test")
                || !channels.getWeb().isEnabled()
                || !loopback(environment)) {
            return false;
        }
        UUID organizationId = channels.getWeb().getSubject().getOrganizationId();
        UUID membershipId = channels.getWeb().getSubject().getMembershipId();
        return LocalDemoFixture.isCanonical(organizationId, membershipId);
    }

    @Override
    public Optional<CustomerCardSubject> current() {
        if (!demoConfigured(environment, channels) || !LocalDemoFixture.confirmed(jdbc)) {
            return Optional.empty();
        }
        return Optional.of(new CustomerCardSubject(
                LocalDemoFixture.ORGANIZATION_ID, LocalDemoFixture.MEMBERSHIP_ID));
    }

    private static boolean loopback(Environment environment) {
        String address = environment.getProperty("server.address");
        return "127.0.0.1".equals(address) || "localhost".equals(address) || "::1".equals(address);
    }
}
