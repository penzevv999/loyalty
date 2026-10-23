package dev.loyalty.platform.infrastructure.outbox.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;

@ConfigurationProperties(prefix = "app.outbox.dispatch")
public class OutboxDispatchProperties {

    private boolean enabled = false;
    private int batchSize = 20;
    private Duration pollInterval = Duration.ofSeconds(2);
    private Duration leaseDuration = Duration.ofSeconds(30);
    private Duration transportTimeout = Duration.ofSeconds(10);
    private int maxAttempts = 12;
    private Duration retryBase = Duration.ofSeconds(5);
    private Duration retryCap = Duration.ofMinutes(15);
    private String workerId;

    public void validate(Environment environment) {
        if (batchSize < 1 || batchSize > 50) {
            throw new IllegalStateException("app.outbox.dispatch.batch-size must be between 1 and 50");
        }
        if (pollInterval == null || pollInterval.compareTo(Duration.ofMillis(500)) < 0) {
            throw new IllegalStateException("app.outbox.dispatch.poll-interval must be at least 500ms");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalStateException("app.outbox.dispatch.lease-duration must be positive");
        }
        if (environment.matchesProfiles("prod") && leaseDuration.compareTo(Duration.ofSeconds(5)) < 0) {
            throw new IllegalStateException("app.outbox.dispatch.lease-duration must be at least 5s in production");
        }
        if (transportTimeout == null || transportTimeout.isZero() || transportTimeout.isNegative()
                || transportTimeout.compareTo(leaseDuration) >= 0) {
            throw new IllegalStateException("app.outbox.dispatch.transport-timeout must be positive and shorter than lease-duration");
        }
        if (maxAttempts < 1 || maxAttempts > 100) {
            throw new IllegalStateException("app.outbox.dispatch.max-attempts must be between 1 and 100");
        }
        if (retryBase == null || retryBase.isZero() || retryBase.isNegative()) {
            throw new IllegalStateException("app.outbox.dispatch.retry-base must be positive");
        }
        if (retryCap == null || retryCap.compareTo(retryBase) < 0) {
            throw new IllegalStateException("app.outbox.dispatch.retry-cap must be greater than or equal to retry-base");
        }
        if (workerId != null && !workerId.isBlank() && workerId.length() > 100) {
            throw new IllegalStateException("app.outbox.dispatch.worker-id must be at most 100 characters");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = pollInterval;
    }

    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    public void setLeaseDuration(Duration leaseDuration) {
        this.leaseDuration = leaseDuration;
    }

    public Duration getTransportTimeout() {
        return transportTimeout;
    }

    public void setTransportTimeout(Duration transportTimeout) {
        this.transportTimeout = transportTimeout;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public Duration getRetryBase() {
        return retryBase;
    }

    public void setRetryBase(Duration retryBase) {
        this.retryBase = retryBase;
    }

    public Duration getRetryCap() {
        return retryCap;
    }

    public void setRetryCap(Duration retryCap) {
        this.retryCap = retryCap;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }
}
