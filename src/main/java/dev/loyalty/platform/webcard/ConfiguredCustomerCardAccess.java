package dev.loyalty.platform.webcard;

import java.util.Optional;
import java.util.UUID;

import org.springframework.core.env.Environment;

/**
 * Binds a card to a server-configured subject. There is no customer session in this
 * release, so production never receives a subject and URL parameters are ignored.
 */
public final class ConfiguredCustomerCardAccess implements CustomerCardAccess {

    private final Environment environment;
    private final LoyaltyChannelProperties channels;

    public ConfiguredCustomerCardAccess(Environment environment, LoyaltyChannelProperties channels) {
        this.environment = environment;
        this.channels = channels;
    }

    @Override
    public Optional<CustomerCardSubject> current() {
        if (!channels.getWeb().isEnabled() || environment.matchesProfiles("prod")) {
            return Optional.empty();
        }
        UUID organizationId = channels.getWeb().getSubject().getOrganizationId();
        UUID membershipId = channels.getWeb().getSubject().getMembershipId();
        if (organizationId == null || membershipId == null) {
            return Optional.empty();
        }
        return Optional.of(new CustomerCardSubject(organizationId, membershipId));
    }
}
