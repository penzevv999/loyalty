package dev.loyalty.platform.infrastructure.outbox.worker;

public interface OutboxDispatchService {

    PollResult pollOnce();
}
