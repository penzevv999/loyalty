package dev.loyalty.platform.loyalty.rules;

public record PointsRules(int cashbackPercent, int maxRedemptionPercent, int pointsLifetimeDays) implements ProgramRules {
}
