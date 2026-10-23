package dev.loyalty.platform.loyalty.api;

import java.util.UUID;

/**
 * {@code staffUserId} is an in-process lookup id. It is not proof that the caller is authenticated.
 */
public record AccountStateQuery(
        UUID organizationId,
        UUID locationId,
        UUID membershipId,
        UUID staffUserId,
        String assetType) {
}
