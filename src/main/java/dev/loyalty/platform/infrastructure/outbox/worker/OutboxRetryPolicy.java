package dev.loyalty.platform.infrastructure.outbox.worker;

import java.time.Duration;

public final class OutboxRetryPolicy {

    private OutboxRetryPolicy() {
    }

    public static Duration delay(int attemptCount, Duration base, Duration cap) {
        if (attemptCount < 1) {
            throw new IllegalArgumentException("attemptCount");
        }
        if (base == null || cap == null || base.isZero() || base.isNegative() || cap.compareTo(base) < 0) {
            throw new IllegalArgumentException("backoff");
        }
        int exponent = Math.min(attemptCount - 1, 30);
        long baseMillis = base.toMillis();
        long factor = 1L << exponent;
        long multiplied = baseMillis > Long.MAX_VALUE / factor ? Long.MAX_VALUE : Math.multiplyExact(baseMillis, factor);
        return Duration.ofMillis(Math.min(multiplied, cap.toMillis()));
    }
}
