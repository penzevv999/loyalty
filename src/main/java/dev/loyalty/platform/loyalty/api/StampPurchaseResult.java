package dev.loyalty.platform.loyalty.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

public record StampPurchaseResult(
        UUID operationId,
        UUID organizationId,
        UUID membershipId,
        UUID programVersionId,
        Instant committedAt,
        UUID accountId,
        long accountVersion,
        long balance,
        long grossKopeks,
        int stampsEarned,
        List<UUID> issuedRewardIds,
        Long openCycleOrdinal,
        Long openCycleProgress,
        Integer openCycleThreshold,
        JsonNode responseSnapshot) {

    public StampPurchaseResult {
        issuedRewardIds = issuedRewardIds == null ? List.of() : List.copyOf(issuedRewardIds);
        responseSnapshot = ResponseSnapshots.copy(responseSnapshot);
    }

    @Override
    public JsonNode responseSnapshot() {
        return ResponseSnapshots.copy(responseSnapshot);
    }
}
