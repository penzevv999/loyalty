package dev.loyalty.platform.identity.application;

import java.util.Optional;

public interface StaffPrincipalResolver {

    StaffPrincipal requireBearer(String token);

    StaffPrincipal requireSession(java.util.UUID sessionId);

    Optional<StaffPrincipal> findForLogout(String token);
}
