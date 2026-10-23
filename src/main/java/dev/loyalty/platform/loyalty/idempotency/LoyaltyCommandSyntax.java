package dev.loyalty.platform.loyalty.idempotency;

import java.util.UUID;

import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;

public final class LoyaltyCommandSyntax {

    public static final int MIN_PAID_COFFEE_UNITS = 1;
    public static final int MAX_PAID_COFFEE_UNITS = 100;
    public static final int MIN_REWARD_IDS = 1;
    public static final int MAX_REWARD_IDS = 50;

    private LoyaltyCommandSyntax() {
    }

    public static void check(PointsPurchaseCommand command) {
        if (command == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        requireContext(command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        IdempotencyKey.check(command.idempotencyKey());
        if (command.grossKopeks() <= 0 || command.pointsToRedeem() < 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
    }

    public static void check(StampPurchaseCommand command) {
        if (command == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        requireContext(command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        IdempotencyKey.check(command.idempotencyKey());
        if (command.grossKopeks() <= 0
                || command.paidCoffeeUnits() < MIN_PAID_COFFEE_UNITS
                || command.paidCoffeeUnits() > MAX_PAID_COFFEE_UNITS) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
    }

    public static void check(RewardRedemptionCommand command) {
        if (command == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        requireContext(command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        IdempotencyKey.check(command.idempotencyKey());
        if (command.rewardIds() == null
                || command.rewardIds().size() < MIN_REWARD_IDS
                || command.rewardIds().size() > MAX_REWARD_IDS) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        if (command.rewardIds().stream().distinct().count() != command.rewardIds().size()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
    }

    public static void check(AccountStateQuery query) {
        if (query == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        requireContext(query.organizationId(), query.locationId(), query.membershipId(), query.staffUserId());
        if (!"POINTS".equals(query.assetType()) && !"STAMPS".equals(query.assetType())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
    }

    private static void requireContext(UUID organizationId, UUID locationId, UUID membershipId, UUID staffUserId) {
        if (organizationId == null || locationId == null || membershipId == null || staffUserId == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
    }
}
