package dev.loyalty.platform.loyalty.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

public record RewardRedemptionResult(
        UUID operationId,
        UUID organizationId,
        UUID membershipId,
        Instant committedAt,
        UUID accountId,
        long accountVersion,
        long balance,
        List<UUID> redeemedRewardIds,
        JsonNode responseSnapshot) {

    public RewardRedemptionResult {
        redeemedRewardIds = redeemedRewardIds == null ? List.of() : List.copyOf(redeemedRewardIds);
        responseSnapshot = ResponseSnapshots.copy(responseSnapshot);
    }

    @Override
    public JsonNode responseSnapshot() {
        return ResponseSnapshots.copy(responseSnapshot);
    }
}
