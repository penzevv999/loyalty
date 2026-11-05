package dev.loyalty.platform.organizations.web;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.identity.validation.CodePointSize;
import dev.loyalty.platform.organizations.application.OrganizationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class OrganizationController {

    private final OrganizationService organizations;

    public OrganizationController(OrganizationService organizations) {
        this.organizations = organizations;
    }

    @PostMapping("/organizations")
    ResponseEntity<OrganizationService.AppliedOrganization> apply(
            @AuthenticationPrincipal StaffPrincipal principal,
            @Valid @RequestBody ApplyRequest request) {
        return ResponseEntity.status(201).body(organizations.apply(principal, new OrganizationService.OrganizationApplication(
                request.inn(), request.legalName(), request.displayName(), request.contactName(), request.contactEmail(), request.timezoneId())));
    }

    @GetMapping("/organizations/{organizationId}")
    OrganizationService.OrganizationView get(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId) {
        return organizations.getOwn(principal, organizationId);
    }

    @PostMapping("/platform/organizations/{organizationId}/decisions")
    OrganizationService.DecisionResult decide(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant,
            @Valid @RequestBody DecisionRequest request) {
        return organizations.decide(principal, organizationId, request.decision(), request.reason(), grant);
    }

    @PostMapping("/organizations/{organizationId}/locations")
    ResponseEntity<OrganizationService.LocationView> createLocation(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant,
            @Valid @RequestBody LocationRequest request) {
        return ResponseEntity.status(201).body(organizations.createLocation(
                principal, organizationId, request.name(), request.addressText(), grant));
    }

    @PostMapping("/organizations/{organizationId}/locations/{locationId}/archive")
    OrganizationService.LocationView archive(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID locationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        return organizations.archive(principal, organizationId, locationId, grant);
    }

    @PostMapping("/organizations/{organizationId}/locations/{locationId}/restore")
    OrganizationService.LocationView restore(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID locationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        return organizations.restore(principal, organizationId, locationId, grant);
    }

    @PostMapping("/organizations/{organizationId}/invitations")
    ResponseEntity<OrganizationService.CreatedInvitation> invite(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant,
            @Valid @RequestBody InvitationRequest request) {
        return ResponseEntity.status(201).body(organizations.invite(
                principal, organizationId, request.role(), request.locationId(), grant));
    }

    @PostMapping("/organizations/{organizationId}/invitations/{invitationId}/revoke")
    ResponseEntity<Void> revokeInvite(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID invitationId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        organizations.revokeInvite(principal, organizationId, invitationId, grant);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/invitations/accept")
    OrganizationService.AcceptedInvitation accept(
            @AuthenticationPrincipal StaffPrincipal principal,
            @Valid @RequestBody AcceptRequest request) {
        return organizations.accept(principal, request.inviteToken());
    }

    @PostMapping("/organizations/{organizationId}/staff/{staffUserId}/roles/{role}/revoke")
    ResponseEntity<Void> revokeRole(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID staffUserId,
            @PathVariable String role,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant) {
        organizations.revokeRole(principal, organizationId, staffUserId, role, grant);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/organizations/{organizationId}/staff/{staffUserId}/password")
    ResponseEntity<Void> replacePassword(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable UUID organizationId,
            @PathVariable UUID staffUserId,
            @RequestHeader(value = "X-Admin-Grant", required = false) String grant,
            @Valid @RequestBody PasswordRequest request) {
        organizations.replacePassword(principal, organizationId, staffUserId, request.password(), grant);
        return ResponseEntity.noContent().build();
    }

    public record ApplyRequest(
            @NotBlank @Pattern(regexp = "\\d{10}|\\d{12}") String inn,
            @NotBlank @Size(max = 300) String legalName,
            @NotBlank @Size(max = 150) String displayName,
            @NotBlank @Size(max = 150) String contactName,
            @NotBlank @Size(min = 3, max = 254) @Pattern(regexp = "^[^\\s@]+@[^\\s@]+$") String contactEmail,
            @NotBlank @Size(max = 100) String timezoneId) {
    }

    public record DecisionRequest(
            @NotBlank @Pattern(regexp = "APPROVE|REJECT") String decision,
            @NotBlank @Size(max = 1000) String reason) {
    }

    public record LocationRequest(
            @NotBlank @Size(max = 150) String name,
            @NotBlank @Size(max = 500) String addressText) {
    }

    public record InvitationRequest(
            @NotBlank @Pattern(regexp = "ADMIN|BARISTA") String role,
            UUID locationId) {
    }

    public record AcceptRequest(@NotBlank @Size(min = 32, max = 512) String inviteToken) {
    }

    public record PasswordRequest(
            @NotBlank
            @CodePointSize(min = StaffCredentials.PASSWORD_MIN_CODE_POINTS, max = StaffCredentials.PASSWORD_MAX_CODE_POINTS)
            String password) {
    }
}
