package dev.loyalty.platform.customers.application;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface MembershipReader {

    Optional<MembershipView> findByOrganizationAndId(UUID organizationId, UUID membershipId);

    record MembershipView(UUID organizationId, UUID membershipId, UUID customerId, String state, Instant frozenAt) {
    }
}
