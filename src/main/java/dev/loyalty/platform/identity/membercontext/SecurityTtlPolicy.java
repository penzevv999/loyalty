package dev.loyalty.platform.identity.membercontext;

import java.time.Duration;

/**
 * Explicit lifetimes for one operation. The upper bound is a guard against an unbounded
 * value. It is not an approved production TTL, and 120 seconds is not a default.
 */
public record SecurityTtlPolicy(Duration challengeLifetime, Duration contextLifetime) {

    public static final Duration MAXIMUM = Duration.ofHours(1);

    public SecurityTtlPolicy {
        challengeLifetime = requireBounded(challengeLifetime);
        contextLifetime = requireBounded(contextLifetime);
    }

    public double challengeSeconds() {
        return seconds(challengeLifetime);
    }

    public double contextSeconds() {
        return seconds(contextLifetime);
    }

    private static Duration requireBounded(Duration value) {
        if (value == null || value.isZero() || value.isNegative() || value.compareTo(MAXIMUM) > 0) {
            throw new IllegalArgumentException("Security lifetime must be positive and at most one hour");
        }
        return value;
    }

    private static double seconds(Duration value) {
        return value.toNanos() / 1_000_000_000d;
    }
}
