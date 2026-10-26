package dev.loyalty.platform.customer;

import java.util.UUID;

public record CardSubject(UUID organizationId, UUID membershipId) {
}
