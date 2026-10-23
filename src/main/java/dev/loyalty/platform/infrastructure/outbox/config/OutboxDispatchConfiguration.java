package dev.loyalty.platform.infrastructure.outbox.config;

import java.util.concurrent.atomic.AtomicBoolean;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransport;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxRepository;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxDispatchService;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxDispatchSettings;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxPoller;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnProperty(prefix = "app.outbox.dispatch", name = "enabled", havingValue = "true")
public class OutboxDispatchConfiguration {

    @Bean
    OutboxDispatchService outboxDispatchService(
            JdbcOutboxRepository repository,
            ObjectProvider<OutboxTransport> transports,
            OutboxDispatchProperties properties,
            MeterRegistry meters) {
        OutboxTransport transport = transports.getIfAvailable();
        if (transport == null) {
            throw new IllegalStateException(
                    "app.outbox.dispatch.enabled=true requires an OutboxTransport bean; refusing to mark deliveries published");
        }
        OutboxDispatchSettings settings = new OutboxDispatchSettings(
                properties.getBatchSize(),
                properties.getLeaseDuration(),
                properties.getMaxAttempts(),
                properties.getRetryBase(),
                properties.getRetryCap(),
                OutboxWorkerIds.resolve(properties.getWorkerId()));
        return new OutboxPoller(repository, transport, settings, meters);
    }

    @Bean
    SmartLifecycle outboxDispatchLoop(OutboxDispatchService dispatch, OutboxDispatchProperties properties) {
        return new OutboxDispatchLoop(dispatch, properties);
    }

    static final class OutboxDispatchLoop implements SmartLifecycle {

        private static final Logger log = LoggerFactory.getLogger(OutboxDispatchLoop.class);

        private final OutboxDispatchService dispatch;
        private final OutboxDispatchProperties properties;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private ThreadPoolTaskScheduler scheduler;

        OutboxDispatchLoop(OutboxDispatchService dispatch, OutboxDispatchProperties properties) {
            this.dispatch = dispatch;
            this.properties = properties;
        }

        @Override
        public void start() {
            ThreadPoolTaskScheduler pool = new ThreadPoolTaskScheduler();
            pool.setPoolSize(1);
            pool.setThreadNamePrefix("outbox-dispatch-");
            pool.setWaitForTasksToCompleteOnShutdown(true);
            pool.setAwaitTerminationSeconds(2);
            pool.initialize();
            pool.scheduleWithFixedDelay(() -> {
                try {
                    dispatch.pollOnce();
                } catch (RuntimeException ex) {
                    log.warn("Outbox poll failed exception={}", ex.getClass().getName());
                }
            }, properties.getPollInterval());
            this.scheduler = pool;
            running.set(true);
        }

        @Override
        public void stop() {
            running.set(false);
            if (scheduler != null) {
                scheduler.shutdown();
            }
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }
    }
}
