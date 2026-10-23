package dev.loyalty.platform.infrastructure.outbox.worker;

public record PollResult(int claimed, int published, int retryScheduled, int dead, int staleAckOrNack) {
}
