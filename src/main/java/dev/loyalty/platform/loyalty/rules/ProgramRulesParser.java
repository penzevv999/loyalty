package dev.loyalty.platform.loyalty.rules;

import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class ProgramRulesParser {

    private static final Set<String> POINTS_KEYS = Set.of(
            "rulesSchemaVersion", "cashbackPercent", "maxRedemptionPercent", "pointsLifetimeDays");
    private static final Set<String> STAMP_KEYS = Set.of("rulesSchemaVersion", "threshold");

    private final ObjectMapper json;

    public ProgramRulesParser(ObjectMapper json) {
        this.json = json;
    }

    public ProgramRules parse(String programType, String rulesJson) {
        if (rulesJson == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        JsonNode node;
        try {
            node = json.readTree(rulesJson);
        } catch (RuntimeException ex) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        return parse(programType, node);
    }

    public ProgramRules parse(String programType, JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        if ("POINTS".equals(programType)) {
            requireExactKeys(node, POINTS_KEYS);
            requireSchemaVersion(node);
            return new PointsRules(
                    requiredInt(node, "cashbackPercent", 1, 30),
                    requiredInt(node, "maxRedemptionPercent", 1, 100),
                    requiredInt(node, "pointsLifetimeDays", 1, 36500));
        }
        if ("STAMPS".equals(programType)) {
            requireExactKeys(node, STAMP_KEYS);
            requireSchemaVersion(node);
            return new StampRules(requiredInt(node, "threshold", 1, 100000));
        }
        throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
    }

    private static void requireExactKeys(JsonNode node, Set<String> allowed) {
        int seen = 0;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            seen++;
            if (!allowed.contains(field.getKey())) {
                throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
            }
        }
        if (seen != allowed.size()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
    }

    private static void requireSchemaVersion(JsonNode node) {
        if (requiredInt(node, "rulesSchemaVersion", 1, 1) != 1) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
    }

    private static int requiredInt(JsonNode object, String field, int min, int max) {
        JsonNode node = object.get(field);
        if (node == null || node.isNull() || !node.isNumber() || !node.isIntegralNumber()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        BigInteger value;
        try {
            value = new BigInteger(node.toString());
        } catch (RuntimeException ex) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        if (value.compareTo(BigInteger.valueOf(min)) < 0 || value.compareTo(BigInteger.valueOf(max)) > 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_RULES);
        }
        return value.intValue();
    }
}
