package dev.loyalty.platform.loyalty.api;

import java.util.UUID;

public record AccountState(
        UUID organizationId,
        UUID membershipId,
        String assetType,
        UUID accountId,
        long balance,
        long version) {
}
