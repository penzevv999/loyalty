package dev.loyalty.platform.infrastructure.outbox.worker;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransport;
import dev.loyalty.platform.infrastructure.outbox.api.PermanentDeliveryException;
import dev.loyalty.platform.infrastructure.outbox.jdbc.ClaimedEvent;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxRepository;
import dev.loyalty.platform.infrastructure.outbox.jdbc.OutboxErrorCodes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class OutboxPoller implements OutboxDispatchService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);

    private final JdbcOutboxRepository repository;
    private final OutboxTransport transport;
    private final OutboxDispatchSettings settings;
    private final Counter claimed;
    private final Counter published;
    private final Counter retry;
    private final Counter dead;
    private final Counter staleAck;
    private final Counter deliveryError;

    public OutboxPoller(
            JdbcOutboxRepository repository,
            OutboxTransport transport,
            OutboxDispatchSettings settings,
            MeterRegistry meters) {
        this.repository = repository;
        this.transport = transport;
        this.settings = settings;
        this.claimed = meters.counter("outbox.claimed");
        this.published = meters.counter("outbox.published");
        this.retry = meters.counter("outbox.retry");
        this.dead = meters.counter("outbox.dead");
        this.staleAck = meters.counter("outbox.stale_ack");
        this.deliveryError = meters.counter("outbox.delivery_error");
    }

    @Override
    public PollResult pollOnce() {
        int reaped = repository.reapExhausted(settings.maxAttempts(), settings.batchSize());
        if (reaped > 0) {
            dead.increment(reaped);
        }
        var batch = repository.claimBatch(
                settings.batchSize(),
                settings.workerId(),
                settings.leaseDuration(),
                settings.maxAttempts());
        if (!batch.isEmpty()) {
            claimed.increment(batch.size());
        }
        int publishedCount = 0;
        int retryCount = 0;
        int deadCount = reaped;
        int staleCount = 0;
        for (ClaimedEvent event : batch) {
            try {
                transport.deliver(event.message());
                if (repository.acknowledge(event.id(), event.leaseOwner(), event.leaseToken()) == 1) {
                    publishedCount++;
                    published.increment();
                } else {
                    staleCount++;
                    staleAck.increment();
                }
            } catch (PermanentDeliveryException ex) {
                deliveryError.increment();
                log.warn("Outbox permanent delivery failure eventId={} exception={}",
                        event.id(), ex.getClass().getName());
                if (repository.markDead(event.id(), event.leaseOwner(), event.leaseToken(),
                        OutboxErrorCodes.DELIVERY_PERMANENT) == 1) {
                    deadCount++;
                    dead.increment();
                } else {
                    staleCount++;
                    staleAck.increment();
                }
            } catch (Exception ex) {
                deliveryError.increment();
                log.warn("Outbox retryable delivery failure eventId={} exception={}",
                        event.id(), ex.getClass().getName());
                if (event.attemptCount() >= settings.maxAttempts()) {
                    if (repository.markDead(event.id(), event.leaseOwner(), event.leaseToken(),
                            OutboxErrorCodes.RETRY_EXHAUSTED) == 1) {
                        deadCount++;
                        dead.increment();
                    } else {
                        staleCount++;
                        staleAck.increment();
                    }
                } else if (repository.scheduleRetry(
                        event.id(),
                        event.leaseOwner(),
                        event.leaseToken(),
                        OutboxRetryPolicy.delay(event.attemptCount(), settings.retryBase(), settings.retryCap())) == 1) {
                    retryCount++;
                    retry.increment();
                } else {
                    staleCount++;
                    staleAck.increment();
                }
            }
        }
        return new PollResult(batch.size(), publishedCount, retryCount, deadCount, staleCount);
    }
}
