package dev.loyalty.platform.infrastructure.outbox.config;

import java.net.InetAddress;
import java.util.UUID;

public final class OutboxWorkerIds {

    private OutboxWorkerIds() {
    }

    public static String resolve(String configured) {
        if (configured != null && !configured.isBlank()) {
            if (configured.length() > 100) {
                throw new IllegalStateException("app.outbox.dispatch.worker-id must be at most 100 characters");
            }
            return configured;
        }
        String host = "worker";
        try {
            String candidate = InetAddress.getLocalHost().getHostName();
            if (candidate != null && !candidate.isBlank()) {
                host = candidate;
            }
        } catch (Exception ignored) {
            host = "worker";
        }
        host = host.replaceAll("[^A-Za-z0-9._-]", "-");
        if (host.isBlank()) {
            host = "worker";
        }
        String id = host + "-" + UUID.randomUUID();
        return id.length() <= 100 ? id : id.substring(0, 100);
    }
}
