package dev.loyalty.platform.infrastructure.outbox.worker;

import java.time.Duration;

public record OutboxDispatchSettings(
        int batchSize,
        Duration leaseDuration,
        int maxAttempts,
        Duration retryBase,
        Duration retryCap,
        String workerId) {
}
