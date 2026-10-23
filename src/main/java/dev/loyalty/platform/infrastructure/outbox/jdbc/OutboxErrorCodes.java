package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.util.Set;

public final class OutboxErrorCodes {

    public static final String DELIVERY_RETRYABLE = "DELIVERY_RETRYABLE";
    public static final String DELIVERY_PERMANENT = "DELIVERY_PERMANENT";
    public static final String RETRY_EXHAUSTED = "RETRY_EXHAUSTED";
    public static final String LEASE_EXPIRED_MAX_ATTEMPTS = "LEASE_EXPIRED_MAX_ATTEMPTS";

    public static final Set<String> ALLOWED = Set.of(
            DELIVERY_RETRYABLE,
            DELIVERY_PERMANENT,
            RETRY_EXHAUSTED,
            LEASE_EXPIRED_MAX_ATTEMPTS);

    private OutboxErrorCodes() {
    }
}
