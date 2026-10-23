package dev.loyalty.platform.organizations.web;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.organizations.application.OrganizationService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/organizations/{organizationId}/staff/{staffUserId}/locations/{locationId}/assignment")
public class AssignmentController {

    private final OrganizationService organizations;

    public AssignmentController(OrganizationService organizations) {
        this.organizations = organizations;
    }

    @PutMapping
    ResponseEntity<Void> assign(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID staffUserId,
            @PathVariable UUID locationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        organizations.assign(principal, organizationId, staffUserId, locationId, grant);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping
    ResponseEntity<Void> unassign(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID staffUserId,
            @PathVariable UUID locationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        organizations.unassign(principal, organizationId, staffUserId, locationId, grant);
        return ResponseEntity.noContent().build();
    }
}
