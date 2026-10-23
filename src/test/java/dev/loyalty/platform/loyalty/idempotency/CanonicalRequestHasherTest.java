package dev.loyalty.platform.loyalty.idempotency;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalRequestHasherTest {

    private final UUID organizationId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final UUID locationId = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private final UUID membershipId = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private final UUID staffUserId = UUID.fromString("00000000-0000-0000-0000-000000000004");

    @Test
    void hashIsStableAndChangesWhenSemanticsChange() {
        PointsPurchaseCommand command = points(50_000L, 100L, "key-1");
        byte[] first = CanonicalRequestHasher.hash(command);
        byte[] second = CanonicalRequestHasher.hash(command);

        assertThat(first).hasSize(32).isEqualTo(second);
        assertThat(CanonicalRequestHasher.hash(points(50_001L, 100L, "key-1"))).isNotEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(points(50_000L, 101L, "key-1"))).isNotEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(new PointsPurchaseCommand(
                organizationId, locationId, UUID.randomUUID(), staffUserId, "key-1", 50_000L, 100L))).isNotEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(new PointsPurchaseCommand(
                organizationId, locationId, membershipId, UUID.randomUUID(), "key-1", 50_000L, 100L))).isNotEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(new PointsPurchaseCommand(
                organizationId, UUID.randomUUID(), membershipId, staffUserId, "key-1", 50_000L, 100L))).isNotEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(points(50_000L, 100L, "other-key"))).isEqualTo(first);
        assertThat(CanonicalRequestHasher.hash(new StampPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, "key-1", 50_000L, 1))).isNotEqualTo(first);
    }

    @Test
    void rewardIdOrderDoesNotChangeHashAndDuplicatesAreRejected() {
        UUID firstId = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        UUID secondId = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
        byte[] forward = CanonicalRequestHasher.hash(rewards(List.of(firstId, secondId)));
        byte[] reverse = CanonicalRequestHasher.hash(rewards(List.of(secondId, firstId)));

        assertThat(reverse).isEqualTo(forward);
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(rewards(List.of(firstId, firstId))))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
    }

    @Test
    void rejectsRewardListBoundsAndNullIds() {
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(rewards(List.of())))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
        List<UUID> fifty = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            fifty.add(new UUID(0L, i + 1L));
        }
        assertThat(CanonicalRequestHasher.hash(rewards(fifty))).hasSize(32);
        fifty.add(new UUID(0L, 99L));
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(rewards(fifty)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
        assertThatThrownBy(() -> new RewardRedemptionCommand(
                organizationId, locationId, membershipId, staffUserId, "key-1", Arrays.asList(UUID.randomUUID(), null)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
    }

    @Test
    void enforcesIdempotencyKeyAndPurchaseBounds() {
        assertThat(CanonicalRequestHasher.hash(points(1L, 0L, "a"))).hasSize(32);
        assertThat(CanonicalRequestHasher.hash(points(1L, 0L, "a".repeat(128)))).hasSize(32);
        assertThat(CanonicalRequestHasher.hash(new StampPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, "!ok.key_1", 1L, 1))).hasSize(32);
        assertThat(CanonicalRequestHasher.hash(new StampPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, "k", 1L, 100))).hasSize(32);

        assertInvalidKey("");
        assertInvalidKey("a".repeat(129));
        assertInvalidKey(" ");
        assertInvalidKey("a b");
        assertInvalidKey("a\tb");
        assertInvalidKey("a\n");
        assertInvalidKey("ключ");

        assertInvalidCommand(points(0L, 0L, "key"));
        assertInvalidCommand(points(-1L, 0L, "key"));
        assertInvalidCommand(points(10L, -1L, "key"));
        assertInvalidCommand(new StampPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, "key", 10L, 0));
        assertInvalidCommand(new StampPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, "key", 10L, 101));
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(new PointsPurchaseCommand(
                null, locationId, membershipId, staffUserId, "key", 10L, 0L)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
    }

    private void assertInvalidKey(String key) {
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(points(10L, 0L, key)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_IDEMPOTENCY_KEY);
    }

    private void assertInvalidCommand(PointsPurchaseCommand command) {
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(command))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
    }

    private void assertInvalidCommand(StampPurchaseCommand command) {
        assertThatThrownBy(() -> CanonicalRequestHasher.hash(command))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
    }

    private PointsPurchaseCommand points(long grossKopeks, long pointsToRedeem, String key) {
        return new PointsPurchaseCommand(
                organizationId, locationId, membershipId, staffUserId, key, grossKopeks, pointsToRedeem);
    }

    private RewardRedemptionCommand rewards(List<UUID> rewardIds) {
        return new RewardRedemptionCommand(
                organizationId, locationId, membershipId, staffUserId, "key-1", rewardIds);
    }
}
