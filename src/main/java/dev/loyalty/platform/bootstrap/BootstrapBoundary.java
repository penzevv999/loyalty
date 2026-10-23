package dev.loyalty.platform.bootstrap;

import dev.loyalty.platform.infrastructure.persistence.InfrastructureSchema;

final class BootstrapBoundary {

    private BootstrapBoundary() {
    }

    static String infrastructureSchema() {
        return InfrastructureSchema.name();
    }
}
