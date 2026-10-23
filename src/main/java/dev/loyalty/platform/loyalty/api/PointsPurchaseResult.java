package dev.loyalty.platform.loyalty.api;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

public record PointsPurchaseResult(
        UUID operationId,
        UUID organizationId,
        UUID membershipId,
        UUID programVersionId,
        Instant committedAt,
        UUID accountId,
        long accountVersion,
        long balance,
        long grossKopeks,
        long cashKopeks,
        long pointsRedeemed,
        long pointsEarned,
        JsonNode responseSnapshot) {

    public PointsPurchaseResult {
        responseSnapshot = ResponseSnapshots.copy(responseSnapshot);
    }

    @Override
    public JsonNode responseSnapshot() {
        return ResponseSnapshots.copy(responseSnapshot);
    }
}
