package dev.loyalty.platform.loyalty.program;

import java.util.UUID;

public interface SameModeProgramResolver {

    /**
     * Reads the tenant's published versions inside the caller transaction.
     * The returned value is not an authorization grant and must not be stored for a later transaction.
     */
    ResolvedProgram resolve(UUID organizationId);
}
