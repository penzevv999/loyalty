package dev.loyalty.platform.customer;

import java.time.Duration;
import java.time.Instant;

public final class CustomerAccessPolicy {

    private CustomerAccessPolicy() {
    }

    public static Instant sessionExpiry(Instant now, Duration ttl) {
        return now.plus(ttl);
    }

    public static Instant absoluteExpiry(Instant issuedAt, Duration ttl) {
        return issuedAt.plus(ttl);
    }

    public static Instant nextIdle(Instant now, Instant absoluteExpiresAt, Duration idleTtl) {
        Instant candidate = now.plus(idleTtl);
        return candidate.isAfter(absoluteExpiresAt) ? absoluteExpiresAt : candidate;
    }
}
