package dev.loyalty.platform.identity.application;

import java.util.UUID;

public interface AdminAuthorization {

    void requireOrganizationGrant(StaffPrincipal principal, UUID organizationId, String grantToken);

    void requirePlatformGrant(StaffPrincipal principal, String grantToken);
}
