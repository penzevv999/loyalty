package dev.loyalty.platform.organizations.application;

import java.util.Optional;
import java.util.UUID;

public interface LocationStatusReader {

    Optional<String> lifecycleStatus(UUID organizationId, UUID locationId);
}
