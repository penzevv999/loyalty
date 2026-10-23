package dev.loyalty.platform.organizations.application;

import java.util.UUID;

public interface RoleReader {

    boolean hasActiveAdmin(UUID organizationId, UUID staffUserId);

    boolean hasActiveBarista(UUID organizationId, UUID staffUserId);

    boolean hasActiveRole(UUID organizationId, UUID staffUserId);
}
