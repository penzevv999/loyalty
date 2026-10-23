package dev.loyalty.platform.loyalty.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

class LoyaltyResultSnapshotTest {

    private static final UUID OPERATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000010");
    private static final UUID ORGANIZATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000011");
    private static final UUID MEMBERSHIP_ID = UUID.fromString("00000000-0000-0000-0000-000000000012");
    private static final UUID PROGRAM_VERSION_ID = UUID.fromString("00000000-0000-0000-0000-000000000013");
    private static final UUID ACCOUNT_ID = UUID.fromString("00000000-0000-0000-0000-000000000014");
    private static final UUID REWARD_ID = UUID.fromString("00000000-0000-0000-0000-000000000015");
    private static final Instant COMMITTED_AT = Instant.parse("2026-10-21T12:00:00Z");

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void pointsSnapshotKeepsOriginalContentWhenInputIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        PointsPurchaseResult result = points(input);

        mutate(input);

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void pointsSnapshotKeepsOriginalContentWhenAccessorResultIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        PointsPurchaseResult result = points(input);

        mutate(result.responseSnapshot());

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void pointsSnapshotProtectsNestedObjectAndArray() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        PointsPurchaseResult result = points(input);

        ((ObjectNode) input.get("account")).put("balance", 999);
        ((ObjectNode) input.get("rewardIds").get(0)).put("id", "changed");
        mutate(result.responseSnapshot());

        JsonNode stored = result.responseSnapshot();
        assertThat(stored).isEqualTo(expected);
        assertThat(stored.get("account").get("balance").intValue()).isEqualTo(20);
        assertThat(stored.get("rewardIds").get(0).get("id").stringValue()).isEqualTo("r1");
    }

    @Test
    void stampSnapshotKeepsOriginalContentWhenInputIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        StampPurchaseResult result = stamps(input);

        mutate(input);

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void stampSnapshotKeepsOriginalContentWhenAccessorResultIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        StampPurchaseResult result = stamps(input);

        mutate(result.responseSnapshot());

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void stampSnapshotProtectsNestedObjectAndArray() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        StampPurchaseResult result = stamps(input);

        ((ObjectNode) input.get("account")).put("balance", 999);
        ((ArrayNode) result.responseSnapshot().get("rewardIds")).add("extra");

        JsonNode stored = result.responseSnapshot();
        assertThat(stored).isEqualTo(expected);
        assertThat(stored.get("rewardIds")).hasSize(1);
        assertThat(stored.get("account").get("balance").intValue()).isEqualTo(20);
    }

    @Test
    void rewardSnapshotKeepsOriginalContentWhenInputIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        RewardRedemptionResult result = rewards(input);

        mutate(input);

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void rewardSnapshotKeepsOriginalContentWhenAccessorResultIsMutated() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        RewardRedemptionResult result = rewards(input);

        mutate(result.responseSnapshot());

        assertThat(result.responseSnapshot()).isEqualTo(expected);
    }

    @Test
    void rewardSnapshotProtectsNestedObjectAndArray() {
        ObjectNode input = snapshot();
        JsonNode expected = input.deepCopy();
        RewardRedemptionResult result = rewards(input);

        ((ObjectNode) input.get("rewardIds").get(0)).put("id", "changed");
        ((ArrayNode) result.responseSnapshot().get("rewardIds")).remove(0);

        JsonNode stored = result.responseSnapshot();
        assertThat(stored).isEqualTo(expected);
        assertThat(stored.get("rewardIds")).hasSize(1);
        assertThat(stored.get("rewardIds").get(0).get("id").stringValue()).isEqualTo("r1");
    }

    private ObjectNode snapshot() {
        ObjectNode root = json.createObjectNode();
        ObjectNode account = json.createObjectNode();
        account.put("balance", 20);
        root.set("account", account);
        ArrayNode rewards = json.createArrayNode();
        ObjectNode reward = json.createObjectNode();
        reward.put("id", "r1");
        rewards.add(reward);
        root.set("rewardIds", rewards);
        return root;
    }

    private static void mutate(JsonNode node) {
        ObjectNode object = (ObjectNode) node;
        object.put("tampered", true);
        ((ObjectNode) object.get("account")).put("balance", 1);
        ((ArrayNode) object.get("rewardIds")).add("extra");
        ((ObjectNode) object.get("rewardIds").get(0)).put("id", "changed");
    }

    private static PointsPurchaseResult points(JsonNode snapshot) {
        return new PointsPurchaseResult(
                OPERATION_ID, ORGANIZATION_ID, MEMBERSHIP_ID, PROGRAM_VERSION_ID, COMMITTED_AT,
                ACCOUNT_ID, 2L, 20L, 50_000L, 40_000L, 100L, 20L, snapshot);
    }

    private static StampPurchaseResult stamps(JsonNode snapshot) {
        return new StampPurchaseResult(
                OPERATION_ID, ORGANIZATION_ID, MEMBERSHIP_ID, PROGRAM_VERSION_ID, COMMITTED_AT,
                ACCOUNT_ID, 3L, 2L, 50_000L, 3, List.of(REWARD_ID), 2L, 2L, 7, snapshot);
    }

    private static RewardRedemptionResult rewards(JsonNode snapshot) {
        return new RewardRedemptionResult(
                OPERATION_ID, ORGANIZATION_ID, MEMBERSHIP_ID, COMMITTED_AT,
                ACCOUNT_ID, 4L, 2L, List.of(REWARD_ID), snapshot);
    }
}
