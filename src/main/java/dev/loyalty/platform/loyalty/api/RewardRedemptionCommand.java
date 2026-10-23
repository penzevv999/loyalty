package dev.loyalty.platform.loyalty.api;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code staffUserId} is an in-process lookup id. It is not proof that the caller is authenticated.
 */
public record RewardRedemptionCommand(
        UUID organizationId,
        UUID locationId,
        UUID membershipId,
        UUID staffUserId,
        String idempotencyKey,
        List<UUID> rewardIds) {

    public RewardRedemptionCommand {
        if (rewardIds != null) {
            if (rewardIds.stream().anyMatch(Objects::isNull)) {
                throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
            }
            rewardIds = List.copyOf(rewardIds);
        }
    }
}
