package dev.loyalty.platform.loyalty.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;

public final class CanonicalRequestHasher {

    private CanonicalRequestHasher() {
    }

    public static byte[] hash(PointsPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        return sha256(String.join("\n",
                "loyalty.command.v1",
                "scope=" + IdempotencyScopes.PURCHASE_POINTS,
                "organizationId=" + command.organizationId(),
                "locationId=" + command.locationId(),
                "membershipId=" + command.membershipId(),
                "staffUserId=" + command.staffUserId(),
                "grossKopeks=" + command.grossKopeks(),
                "pointsToRedeem=" + command.pointsToRedeem()));
    }

    public static byte[] hash(StampPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        return sha256(String.join("\n",
                "loyalty.command.v1",
                "scope=" + IdempotencyScopes.PURCHASE_STAMPS,
                "organizationId=" + command.organizationId(),
                "locationId=" + command.locationId(),
                "membershipId=" + command.membershipId(),
                "staffUserId=" + command.staffUserId(),
                "grossKopeks=" + command.grossKopeks(),
                "paidCoffeeUnits=" + command.paidCoffeeUnits()));
    }

    public static byte[] hash(RewardRedemptionCommand command) {
        LoyaltyCommandSyntax.check(command);
        ArrayList<UUID> ids = new ArrayList<>(command.rewardIds());
        ids.sort(Comparator.naturalOrder());
        String joined = ids.stream().map(UUID::toString).collect(Collectors.joining(","));
        return sha256(String.join("\n",
                "loyalty.command.v1",
                "scope=" + IdempotencyScopes.REWARD_ONLY,
                "organizationId=" + command.organizationId(),
                "locationId=" + command.locationId(),
                "membershipId=" + command.membershipId(),
                "staffUserId=" + command.staffUserId(),
                "rewardIds=" + joined));
    }

    private static byte[] sha256(String canonical) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
