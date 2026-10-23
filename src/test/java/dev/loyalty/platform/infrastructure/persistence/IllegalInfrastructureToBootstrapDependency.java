package dev.loyalty.platform.infrastructure.persistence;

import dev.loyalty.platform.bootstrap.ProductionProfileGuard;

public final class IllegalInfrastructureToBootstrapDependency {

    public Class<?> forbidden() {
        return ProductionProfileGuard.class;
    }
}
