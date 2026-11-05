package dev.loyalty.platform.organizations.application;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import dev.loyalty.platform.customer.EnrollmentCodes;
import dev.loyalty.platform.identity.application.AdminAuthorization;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.application.StaffPrincipalResolver;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.infrastructure.audit.AuditWriter;
import dev.loyalty.platform.organizations.domain.OrganizationRules;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrganizationService implements RoleReader, LocationStatusReader {

    private final JdbcClient jdbc;
    private final AuditWriter audit;
    private final StaffPrincipalResolver sessions;
    private final AdminAuthorization authorization;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    public OrganizationService(
            JdbcClient jdbc,
            AuditWriter audit,
            StaffPrincipalResolver sessions,
            AdminAuthorization authorization,
            PasswordEncoder passwordEncoder,
            Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.sessions = sessions;
        this.authorization = authorization;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    @Transactional
    public AppliedOrganization apply(StaffPrincipal principal, OrganizationApplication request) {
        StaffPrincipal live = sessions.requireSession(principal.sessionId());
        String inn = OrganizationRules.requireInn(request.inn());
        String timezone = OrganizationRules.requireTimezone(request.timezoneId());
        String legalName = OrganizationRules.requireText(request.legalName(), 300);
        String displayName = OrganizationRules.requireText(request.displayName(), 150);
        String contactName = OrganizationRules.requireText(request.contactName(), 150);
        String contactEmail = requireEmail(request.contactEmail());
        UUID correlation = UUID.randomUUID();
        UUID organizationId = jdbc.sql("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values
                    (:inn, :legalName, :displayName, :contactName, :contactEmail, :timezoneId, :applicant)
                returning id
                """)
                .param("inn", inn)
                .param("legalName", legalName)
                .param("displayName", displayName)
                .param("contactName", contactName)
                .param("contactEmail", contactEmail)
                .param("timezoneId", timezone)
                .param("applicant", live.staffUserId())
                .query(UUID.class)
                .single();
        jdbc.sql("""
                insert into organizations.staff_role
                    (organization_id, staff_user_id, role, status, granted_by_user_id)
                values (:organizationId, :userId, 'ADMIN', 'ACTIVE', :userId)
                """)
                .param("organizationId", organizationId)
                .param("userId", live.staffUserId())
                .update();
        audit.append(organizationId, live.staffUserId(), "ORGANIZATION_APPLIED", "ORGANIZATION", organizationId, correlation);
        audit.append(organizationId, live.staffUserId(), "ROLE_GRANTED", "STAFF_ROLE", live.staffUserId(), correlation);
        return new AppliedOrganization(organizationId, "SUBMITTED");
    }

    @Transactional(readOnly = true)
    public OrganizationView getOwn(StaffPrincipal principal, UUID organizationId) {
        StaffPrincipal live = sessions.requireSession(principal.sessionId());
        if (!hasActiveRole(organizationId, live.staffUserId())) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        return jdbc.sql("""
                select id, display_name, approval_status, timezone_id
                from organizations.organization
                where id = :id
                """)
                .param("id", organizationId)
                .query((rs, row) -> new OrganizationView(
                        rs.getObject("id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("approval_status"),
                        rs.getString("timezone_id")))
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
    }

    @Transactional
    public DecisionResult decide(StaffPrincipal principal, UUID organizationId, String decision, String reason, String grantToken) {
        StaffPrincipal live = sessions.requireSession(principal.sessionId());
        lockOrganization(organizationId);
        authorization.requirePlatformGrant(live, grantToken);
        OrgRow org = readOrganization(organizationId);
        if (!"SUBMITTED".equals(org.approvalStatus())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Organization state does not allow this decision");
        }
        Instant now = clock.instant();
        if ("APPROVE".equals(decision)) {
            jdbc.sql("""
                    update organizations.organization
                    set approval_status = 'APPROVED',
                        approved_by = :actor,
                        approved_at = case when approved_at is null then clock_timestamp() else approved_at end,
                        updated_at = :now,
                        version = version + 1
                    where id = :id and approval_status = 'SUBMITTED'
                    """)
                    .param("actor", live.staffUserId())
                    .param("now", offset(now))
                    .param("id", organizationId)
                    .update();
            audit.append(organizationId, live.staffUserId(), "ORGANIZATION_APPROVED", "ORGANIZATION", organizationId, UUID.randomUUID());
            EnrollmentCodes.issue(jdbc, organizationId);
        } else if ("REJECT".equals(decision)) {
            jdbc.sql("""
                    update organizations.organization
                    set approval_status = 'REJECTED', approval_reason = :reason, updated_at = :now, version = version + 1
                    where id = :id and approval_status = 'SUBMITTED'
                    """)
                    .param("reason", OrganizationRules.requireText(reason, 1000))
                    .param("now", offset(now))
                    .param("id", organizationId)
                    .update();
            audit.append(organizationId, live.staffUserId(), "ORGANIZATION_REJECTED", "ORGANIZATION", organizationId, UUID.randomUUID());
        } else {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        OrgRow updated = readOrganization(organizationId);
        return new DecisionResult(organizationId, updated.approvalStatus(), updated.approvedAt());
    }

    @Transactional
    public LocationView createLocation(StaffPrincipal principal, UUID organizationId, String name, String address, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        requireApproved(organizationId);
        String locationName = OrganizationRules.requireText(name, 150);
        String addressText = OrganizationRules.requireText(address, 500);
        UUID locationId = jdbc.sql("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (:organizationId, :name, :address, 'NEW')
                returning id
                """)
                .param("organizationId", organizationId)
                .param("name", locationName)
                .param("address", addressText)
                .query(UUID.class)
                .single();
        audit.append(organizationId, live.staffUserId(), "LOCATION_CREATED", "LOCATION", locationId, UUID.randomUUID());
        return new LocationView(locationId, organizationId, locationName, addressText, "NEW");
    }

    @Transactional
    public LocationView archive(StaffPrincipal principal, UUID organizationId, UUID locationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        LocationRow location = lockLocation(organizationId, locationId);
        if ("ARCHIVED".equals(location.lifecycleStatus())) {
            return location.view();
        }
        jdbc.sql("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp(), version = version + 1
                where organization_id = :organizationId and id = :locationId
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .update();
        var assignments = jdbc.sql("""
                select staff_user_id from organizations.location_assignment
                where organization_id = :organizationId and location_id = :locationId and status = 'ACTIVE'
                for update
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .query(UUID.class)
                .list();
        if (!assignments.isEmpty()) {
            jdbc.sql("""
                    update organizations.location_assignment
                    set status = 'INACTIVE', deactivated_at = clock_timestamp()
                    where organization_id = :organizationId and location_id = :locationId and status = 'ACTIVE'
                    """)
                    .param("organizationId", organizationId)
                    .param("locationId", locationId)
                    .update();
        }
        UUID correlation = UUID.randomUUID();
        audit.append(organizationId, live.staffUserId(), "LOCATION_ARCHIVED", "LOCATION", locationId, correlation);
        for (UUID staffUserId : assignments) {
            auditAssignment(organizationId, live.staffUserId(), "ASSIGNMENT_DEACTIVATED", locationId, staffUserId, correlation);
        }
        return new LocationView(locationId, organizationId, location.name(), location.addressText(), "ARCHIVED");
    }

    @Transactional
    public LocationView restore(StaffPrincipal principal, UUID organizationId, UUID locationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        LocationRow location = lockLocation(organizationId, locationId);
        if ("NEW".equals(location.lifecycleStatus())) {
            return location.view();
        }
        if (!"ARCHIVED".equals(location.lifecycleStatus())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Location cannot be restored");
        }
        jdbc.sql("""
                update organizations.location
                set lifecycle_status = 'NEW', archived_at = null, updated_at = clock_timestamp(), version = version + 1
                where organization_id = :organizationId and id = :locationId and lifecycle_status = 'ARCHIVED'
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .update();
        audit.append(organizationId, live.staffUserId(), "LOCATION_RESTORED", "LOCATION", locationId, UUID.randomUUID());
        return new LocationView(locationId, organizationId, location.name(), location.addressText(), "NEW");
    }

    @Transactional
    public CreatedInvitation invite(StaffPrincipal principal, UUID organizationId, String role, UUID locationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        requireApproved(organizationId);
        if ("ADMIN".equals(role)) {
            if (locationId != null) {
                throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            }
        } else if ("BARISTA".equals(role)) {
            if (locationId == null) {
                throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            }
            LocationRow location = lockLocation(organizationId, locationId);
            if ("ARCHIVED".equals(location.lifecycleStatus())) {
                throw DomainFailure.of(409, "STATE_CONFLICT", "Location is not assignable");
            }
        } else {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        String token = OpaqueTokens.generate();
        Instant now = clock.instant();
        CreatedInvitation created = jdbc.sql("""
                insert into organizations.invitation
                    (organization_id, inviter_user_id, token_sha256, role, location_id, created_at, expires_at)
                values
                    (:organizationId, :inviter, :digest, :role, :locationId, :createdAt, :createdAt + interval '24 hours')
                returning id, expires_at
                """)
                .param("organizationId", organizationId)
                .param("inviter", live.staffUserId())
                .param("digest", OpaqueTokens.sha256(token).orElseThrow())
                .param("role", role)
                .param("locationId", locationId)
                .param("createdAt", offset(now))
                .query((rs, row) -> new CreatedInvitation(
                        rs.getObject("id", UUID.class),
                        token,
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .single();
        audit.append(organizationId, live.staffUserId(), "INVITE_CREATED", "INVITATION", created.invitationId(), UUID.randomUUID());
        return created;
    }

    @Transactional
    public void revokeInvite(StaffPrincipal principal, UUID organizationId, UUID invitationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        InviteRow invite = lockInvite(organizationId, invitationId);
        if (!"PENDING".equals(invite.status())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Invitation cannot be revoked");
        }
        if (!invite.expiresAt().isAfter(clock.instant())) {
            throw DomainFailure.of(409, "INVITATION_EXPIRED", "Invitation has expired");
        }
        jdbc.sql("""
                update organizations.invitation
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where id = :id and status = 'PENDING'
                """)
                .param("id", invitationId)
                .update();
        audit.append(organizationId, live.staffUserId(), "INVITE_REVOKED", "INVITATION", invitationId, UUID.randomUUID());
    }

    @Transactional
    public AcceptedInvitation accept(StaffPrincipal principal, String inviteToken) {
        StaffPrincipal live = sessions.requireSession(principal.sessionId());
        byte[] digest = OpaqueTokens.sha256(inviteToken).orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
        Optional<UUID> organizationId = jdbc.sql("""
                select organization_id from organizations.invitation where token_sha256 = :digest
                """)
                .param("digest", digest)
                .query(UUID.class)
                .optional();
        if (organizationId.isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        lockOrganization(organizationId.get());
        InviteRow invite = jdbc.sql("""
                select id, organization_id, role, location_id, status, expires_at
                from organizations.invitation
                where token_sha256 = :digest
                for update
                """)
                .param("digest", digest)
                .query((rs, row) -> new InviteRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getString("role"),
                        rs.getObject("location_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .single();
        if ("ACCEPTED".equals(invite.status())) {
            throw DomainFailure.of(409, "INVITATION_ALREADY_USED", "Invitation was already used");
        }
        if (!"PENDING".equals(invite.status())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Invitation cannot be accepted");
        }
        if (!invite.expiresAt().isAfter(clock.instant())) {
            throw DomainFailure.of(409, "INVITATION_EXPIRED", "Invitation has expired");
        }
        OrgRow org = readOrganization(invite.organizationId());
        if (!"APPROVED".equals(org.approvalStatus())) {
            throw DomainFailure.of(403, "ORGANIZATION_NOT_APPROVED", "Organization is not approved");
        }
        if (invite.locationId() != null) {
            LocationRow location = lockLocation(invite.organizationId(), invite.locationId());
            if ("ARCHIVED".equals(location.lifecycleStatus())) {
                throw DomainFailure.of(409, "STATE_CONFLICT", "Location is not assignable");
            }
        }
        // The acceptor is the role subject, granted_by, and accepted_by. One row covers every
        // staff-user foreign key written below. It is taken before staff_role so password reset,
        // which locks the user and then the role, cannot deadlock with this transaction.
        lockStaffUser(live.staffUserId());
        jdbc.sql("""
                insert into organizations.staff_role
                    (organization_id, staff_user_id, role, status, granted_by_user_id)
                values (:organizationId, :userId, :role, 'ACTIVE', :userId)
                on conflict (organization_id, staff_user_id, role)
                do update set status = 'ACTIVE', revoked_at = null
                """)
                .param("organizationId", invite.organizationId())
                .param("userId", live.staffUserId())
                .param("role", invite.role())
                .update();
        if (invite.locationId() != null) {
            jdbc.sql("""
                    insert into organizations.location_assignment
                        (organization_id, staff_user_id, location_id, role, status)
                    values (:organizationId, :userId, :locationId, 'BARISTA', 'ACTIVE')
                    on conflict (organization_id, staff_user_id, location_id)
                    do update set status = 'ACTIVE', deactivated_at = null
                    """)
                    .param("organizationId", invite.organizationId())
                    .param("userId", live.staffUserId())
                    .param("locationId", invite.locationId())
                    .update();
        }
        int updated = jdbc.sql("""
                update organizations.invitation
                set status = 'ACCEPTED', accepted_by_user_id = :userId, accepted_at = clock_timestamp()
                where id = :id and status = 'PENDING'
                """)
                .param("userId", live.staffUserId())
                .param("id", invite.id())
                .update();
        if (updated != 1) {
            throw DomainFailure.of(409, "INVITATION_ALREADY_USED", "Invitation was already used");
        }
        UUID correlation = UUID.randomUUID();
        audit.append(invite.organizationId(), live.staffUserId(), "INVITE_ACCEPTED", "INVITATION", invite.id(), correlation);
        audit.append(invite.organizationId(), live.staffUserId(), "ROLE_GRANTED", "STAFF_ROLE", live.staffUserId(), correlation);
        if (invite.locationId() != null) {
            auditAssignment(invite.organizationId(), live.staffUserId(), "ASSIGNMENT_ADDED", invite.locationId(), live.staffUserId(), correlation);
        }
        return new AcceptedInvitation(invite.organizationId(), invite.role(), invite.locationId());
    }

    @Transactional
    public void revokeRole(StaffPrincipal principal, UUID organizationId, UUID staffUserId, String role, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        if (!"ADMIN".equals(role) && !"BARISTA".equals(role)) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        jdbc.sql("select organization_id from organizations.staff_role where organization_id = :id for update")
                .param("id", organizationId)
                .query(UUID.class)
                .list();
        Optional<String> status = jdbc.sql("""
                select status from organizations.staff_role
                where organization_id = :organizationId and staff_user_id = :staffUserId and role = :role
                for update
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("role", role)
                .query(String.class)
                .optional();
        if (status.isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        if (!"ACTIVE".equals(status.get())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Role is already revoked");
        }
        if ("ADMIN".equals(role) && countActiveAdmins(organizationId) <= 1) {
            throw DomainFailure.of(409, "LAST_ADMIN_REQUIRED", "Organization must keep an active administrator");
        }
        jdbc.sql("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = :organizationId and staff_user_id = :staffUserId and role = :role and status = 'ACTIVE'
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("role", role)
                .update();
        UUID correlation = UUID.randomUUID();
        audit.append(organizationId, live.staffUserId(), "ROLE_REVOKED", "STAFF_ROLE", staffUserId, correlation);
        if ("BARISTA".equals(role)) {
            var assignments = jdbc.sql("""
                    select location_id from organizations.location_assignment
                    where organization_id = :organizationId and staff_user_id = :staffUserId and status = 'ACTIVE'
                    for update
                    """)
                    .param("organizationId", organizationId)
                    .param("staffUserId", staffUserId)
                    .query(UUID.class)
                    .list();
            if (!assignments.isEmpty()) {
                jdbc.sql("""
                        update organizations.location_assignment
                        set status = 'INACTIVE', deactivated_at = clock_timestamp()
                        where organization_id = :organizationId and staff_user_id = :staffUserId and status = 'ACTIVE'
                        """)
                        .param("organizationId", organizationId)
                        .param("staffUserId", staffUserId)
                        .update();
                for (UUID locationId : assignments) {
                    auditAssignment(organizationId, live.staffUserId(), "ASSIGNMENT_DEACTIVATED", locationId, staffUserId, correlation);
                }
            }
        }
        if ("ADMIN".equals(role)) {
            jdbc.sql("""
                    update identity.admin_grant
                    set revoked_at = coalesce(revoked_at, clock_timestamp())
                    where organization_id = :organizationId
                      and scope_type = 'ORGANIZATION'
                      and revoked_at is null
                      and staff_session_id in (select id from identity.staff_session where staff_user_id = :staffUserId)
                    """)
                    .param("organizationId", organizationId)
                    .param("staffUserId", staffUserId)
                    .update();
        }
    }

    @Transactional
    public void assign(StaffPrincipal principal, UUID organizationId, UUID staffUserId, UUID locationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        requireApproved(organizationId);
        LocationRow location = lockLocation(organizationId, locationId);
        if ("ARCHIVED".equals(location.lifecycleStatus())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Location is not assignable");
        }
        if (!hasActiveBarista(organizationId, staffUserId)) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Staff member is not an active barista");
        }
        Optional<String> current = jdbc.sql("""
                select status from organizations.location_assignment
                where organization_id = :organizationId and staff_user_id = :staffUserId and location_id = :locationId
                for update
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("locationId", locationId)
                .query(String.class)
                .optional();
        if (current.isPresent() && "ACTIVE".equals(current.get())) {
            return;
        }
        jdbc.sql("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (:organizationId, :staffUserId, :locationId, 'BARISTA', 'ACTIVE')
                on conflict (organization_id, staff_user_id, location_id)
                do update set status = 'ACTIVE', deactivated_at = null
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("locationId", locationId)
                .update();
        audit.append(organizationId, live.staffUserId(), "ASSIGNMENT_ADDED", "LOCATION_ASSIGNMENT", locationId, UUID.randomUUID(), staffUserId);
    }

    @Transactional
    public void unassign(StaffPrincipal principal, UUID organizationId, UUID staffUserId, UUID locationId, String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        Optional<String> current = jdbc.sql("""
                select status from organizations.location_assignment
                where organization_id = :organizationId and staff_user_id = :staffUserId and location_id = :locationId
                for update
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("locationId", locationId)
                .query(String.class)
                .optional();
        if (current.isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        if ("INACTIVE".equals(current.get())) {
            return;
        }
        jdbc.sql("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = :organizationId and staff_user_id = :staffUserId and location_id = :locationId
                  and status = 'ACTIVE'
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("locationId", locationId)
                .update();
        audit.append(organizationId, live.staffUserId(), "ASSIGNMENT_DEACTIVATED", "LOCATION_ASSIGNMENT", locationId, UUID.randomUUID(), staffUserId);
    }

    /**
     * Replaces the global password of a staff account that belongs only to this organization.
     *
     * <p>The account is global, so an organization administrator may change it only when every
     * active role and active location assignment is inside this organization and the account has
     * no active platform role. Otherwise the method refuses and leaves the hash, sessions, and
     * browser rows untouched. The organization row is locked first, then {@code identity.staff_user}
     * {@code FOR UPDATE}, then that user's role, assignment, and platform-role rows in key order.
     * A concurrent role insert also references the user row, so it cannot commit between this check
     * and the hash update. Invitation acceptance takes the same user lock before it writes
     * {@code staff_role}. This does not lock every organization the user might later join.
     *
     * <p>Requires the organization admin grant. Does not create a role, does not accept a phone as
     * proof, and does not return the password. When the reset is allowed, live sessions of that
     * account are revoked in the same transaction.
     */
    @Transactional
    public void replacePassword(
            StaffPrincipal principal,
            UUID organizationId,
            UUID staffUserId,
            String password,
            String grantToken) {
        StaffPrincipal live = requireOrgAdmin(principal, organizationId, grantToken);
        StaffCredentials.requireNewPassword(password);
        Optional<UUID> account = jdbc.sql("""
                select id from identity.staff_user where id = :id for update
                """)
                .param("id", staffUserId)
                .query(UUID.class)
                .optional();
        if (account.isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        requireExclusiveOrganization(organizationId, staffUserId);
        jdbc.sql("""
                update identity.staff_user
                set password_hash = :passwordHash,
                    password_changed_at = clock_timestamp(),
                    failed_login_count = 0,
                    locked_until = null,
                    updated_at = clock_timestamp()
                where id = :id
                """)
                .param("passwordHash", passwordEncoder.encode(password))
                .param("id", staffUserId)
                .update();
        jdbc.sql("""
                update identity.admin_grant
                set revoked_at = coalesce(revoked_at, clock_timestamp())
                where revoked_at is null
                  and staff_session_id in (select id from identity.staff_session where staff_user_id = :id)
                """)
                .param("id", staffUserId)
                .update();
        jdbc.sql("""
                update identity.staff_session
                set revoked_at = coalesce(revoked_at, clock_timestamp())
                where staff_user_id = :id and revoked_at is null
                """)
                .param("id", staffUserId)
                .update();
        audit.append(organizationId, live.staffUserId(), "STAFF_PASSWORD_RESET", "STAFF_USER", staffUserId, UUID.randomUUID());
    }

    @Override
    public boolean hasActiveAdmin(UUID organizationId, UUID staffUserId) {
        return hasRole(organizationId, staffUserId, "ADMIN");
    }

    @Override
    public boolean hasActiveBarista(UUID organizationId, UUID staffUserId) {
        return hasRole(organizationId, staffUserId, "BARISTA");
    }

    @Override
    public boolean hasActiveRole(UUID organizationId, UUID staffUserId) {
        Integer count = jdbc.sql("""
                select count(*) from organizations.staff_role
                where organization_id = :organizationId and staff_user_id = :staffUserId and status = 'ACTIVE'
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .query(Integer.class)
                .single();
        return count > 0;
    }

    @Override
    public Optional<String> lifecycleStatus(UUID organizationId, UUID locationId) {
        return jdbc.sql("""
                select lifecycle_status from organizations.location
                where organization_id = :organizationId and id = :locationId
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .query(String.class)
                .optional();
    }

    /**
     * Locks this user's active-right rows. No active role in this organization is not-found.
     * An active role, assignment, or platform privilege outside this organization is access denied.
     * The denial does not name the other tenant. The caller has not written the password yet, so
     * the exception rolls the transaction back with no hash or session change.
     */
    private void requireExclusiveOrganization(UUID organizationId, UUID staffUserId) {
        java.util.List<UUID> roles = jdbc.sql("""
                select organization_id
                from organizations.staff_role
                where staff_user_id = :staffUserId and status = 'ACTIVE'
                order by organization_id, role
                for update
                """)
                .param("staffUserId", staffUserId)
                .query(UUID.class)
                .list();
        java.util.List<UUID> assignments = jdbc.sql("""
                select organization_id
                from organizations.location_assignment
                where staff_user_id = :staffUserId and status = 'ACTIVE'
                order by organization_id, location_id
                for update
                """)
                .param("staffUserId", staffUserId)
                .query(UUID.class)
                .list();
        Optional<String> platform = jdbc.sql("""
                select status from identity.platform_role
                where staff_user_id = :staffUserId
                for update
                """)
                .param("staffUserId", staffUserId)
                .query(String.class)
                .optional();
        if (roles.stream().noneMatch(organizationId::equals)) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        boolean elsewhere = roles.stream().anyMatch(id -> !organizationId.equals(id))
                || assignments.stream().anyMatch(id -> !organizationId.equals(id));
        boolean platformPrivileged = platform.isPresent() && "ACTIVE".equals(platform.get());
        if (elsewhere || platformPrivileged) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
    }

    private boolean hasRole(UUID organizationId, UUID staffUserId, String role) {
        Integer count = jdbc.sql("""
                select count(*) from organizations.staff_role
                where organization_id = :organizationId and staff_user_id = :staffUserId
                  and role = :role and status = 'ACTIVE'
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("role", role)
                .query(Integer.class)
                .single();
        return count > 0;
    }

    private int countActiveAdmins(UUID organizationId) {
        return jdbc.sql("""
                select count(*)
                from organizations.staff_role r
                join identity.staff_user u on u.id = r.staff_user_id
                where r.organization_id = :organizationId
                  and r.role = 'ADMIN'
                  and r.status = 'ACTIVE'
                  and u.status = 'ACTIVE'
                """)
                .param("organizationId", organizationId)
                .query(Integer.class)
                .single();
    }

    private void auditAssignment(
            UUID organizationId,
            UUID actorUserId,
            String action,
            UUID locationId,
            UUID staffUserId,
            UUID correlationId) {
        audit.append(organizationId, actorUserId, action, "LOCATION_ASSIGNMENT", locationId, correlationId, staffUserId);
    }

    private StaffPrincipal requireOrgAdmin(StaffPrincipal principal, UUID organizationId, String grantToken) {
        StaffPrincipal live = sessions.requireSession(principal.sessionId());
        lockOrganization(organizationId);
        if (!hasActiveAdmin(organizationId, live.staffUserId())) {
            if (hasActiveRole(organizationId, live.staffUserId())) {
                throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
            }
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
        authorization.requireOrganizationGrant(live, organizationId, grantToken);
        return live;
    }

    private void requireApproved(UUID organizationId) {
        if (!"APPROVED".equals(readOrganization(organizationId).approvalStatus())) {
            throw DomainFailure.of(403, "ORGANIZATION_NOT_APPROVED", "Organization is not approved");
        }
    }

    private void lockStaffUser(UUID staffUserId) {
        if (jdbc.sql("select id from identity.staff_user where id = :id for update")
                .param("id", staffUserId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
        }
    }

    private void lockOrganization(UUID organizationId) {
        if (jdbc.sql("select id from organizations.organization where id = :id for update")
                .param("id", organizationId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
    }

    private OrgRow readOrganization(UUID organizationId) {
        return jdbc.sql("""
                select approval_status, approved_at from organizations.organization where id = :id
                """)
                .param("id", organizationId)
                .query((rs, row) -> new OrgRow(
                        rs.getString("approval_status"),
                        rs.getObject("approved_at", OffsetDateTime.class) == null
                                ? null
                                : rs.getObject("approved_at", OffsetDateTime.class).toInstant()))
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
    }

    private LocationRow lockLocation(UUID organizationId, UUID locationId) {
        return jdbc.sql("""
                select name, address_text, lifecycle_status
                from organizations.location
                where organization_id = :organizationId and id = :locationId
                for update
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .query((rs, row) -> new LocationRow(
                        organizationId,
                        locationId,
                        rs.getString("name"),
                        rs.getString("address_text"),
                        rs.getString("lifecycle_status")))
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
    }

    private InviteRow lockInvite(UUID organizationId, UUID invitationId) {
        return jdbc.sql("""
                select id, organization_id, role, location_id, status, expires_at
                from organizations.invitation
                where organization_id = :organizationId and id = :id
                for update
                """)
                .param("organizationId", organizationId)
                .param("id", invitationId)
                .query((rs, row) -> new InviteRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getString("role"),
                        rs.getObject("location_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
    }

    private static String requireEmail(String raw) {
        String email = OrganizationRules.requireText(raw, 254);
        if (email.length() < 3 || !email.matches("^[^\\s@]+@[^\\s@]+$")) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        return email;
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    public record OrganizationApplication(
            String inn, String legalName, String displayName, String contactName, String contactEmail, String timezoneId) {
    }

    public record AppliedOrganization(UUID organizationId, String approvalStatus) {
    }

    public record OrganizationView(UUID organizationId, String displayName, String approvalStatus, String timezoneId) {
    }

    public record DecisionResult(UUID organizationId, String approvalStatus, Instant approvedAt) {
    }

    public record LocationView(UUID locationId, UUID organizationId, String name, String addressText, String lifecycleStatus) {
    }

    public record CreatedInvitation(UUID invitationId, String inviteToken, Instant expiresAt) {
    }

    public record AcceptedInvitation(UUID organizationId, String role, UUID locationId) {
    }

    private record OrgRow(String approvalStatus, Instant approvedAt) {
    }

    private record LocationRow(UUID organizationId, UUID locationId, String name, String addressText, String lifecycleStatus) {
        LocationView view() {
            return new LocationView(locationId, organizationId, name, addressText, lifecycleStatus);
        }
    }

    private record InviteRow(UUID id, UUID organizationId, String role, UUID locationId, String status, Instant expiresAt) {
    }
}
