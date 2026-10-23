package dev.loyalty.platform.identity.web;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.validation.CodePointSize;
import dev.loyalty.platform.identity.validation.PresentedPassword;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/staff")
public class StaffController {

    private final StaffIdentityService identity;

    public StaffController(StaffIdentityService identity) {
        this.identity = identity;
    }

    @PostMapping("/accounts")
    ResponseEntity<StaffIdentityService.RegisteredStaff> register(@Valid @RequestBody RegistrationRequest request) {
        return ResponseEntity.status(201).body(identity.register(request.username(), request.password()));
    }

    @PostMapping("/sessions")
    StaffIdentityService.IssuedSession login(@Valid @RequestBody LoginRequest request) {
        return identity.login(request.username(), request.password());
    }

    @PostMapping("/mfa/totp/enroll")
    StaffIdentityService.TotpEnrollment enroll(@AuthenticationPrincipal StaffPrincipal principal) {
        return identity.enroll(principal);
    }

    @PostMapping("/mfa/totp/confirm")
    ResponseEntity<Void> confirm(@AuthenticationPrincipal StaffPrincipal principal, @Valid @RequestBody CodeRequest request) {
        identity.confirmTotp(principal, request.code());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/mfa/admin-grants")
    StaffIdentityService.IssuedGrant grant(
            @AuthenticationPrincipal StaffPrincipal principal,
            @Valid @RequestBody GrantRequest request) {
        return identity.issueGrant(principal, request.scopeType(), request.organizationId(), request.code());
    }

    public record RegistrationRequest(
            @NotBlank @Size(min = 3, max = 64) String username,
            @NotBlank @CodePointSize(min = StaffCredentials.PASSWORD_MIN_CODE_POINTS, max = StaffCredentials.PASSWORD_MAX_CODE_POINTS) String password) {
    }

    public record LoginRequest(
            @NotBlank @Size(min = 3, max = 64) String username,
            @PresentedPassword String password) {
    }

    public record CodeRequest(@NotBlank @Pattern(regexp = "\\d{6}") String code) {
    }

    public record GrantRequest(
            @NotBlank @Pattern(regexp = "PLATFORM|ORGANIZATION") String scopeType,
            UUID organizationId,
            @NotBlank @Pattern(regexp = "\\d{6}") String code) {
    }
}
