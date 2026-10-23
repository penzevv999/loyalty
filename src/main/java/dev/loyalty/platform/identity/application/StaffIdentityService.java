package dev.loyalty.platform.identity.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import dev.loyalty.platform.identity.domain.AesGcm;
import dev.loyalty.platform.identity.domain.Base32;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.identity.domain.TotpCodes;
import dev.loyalty.platform.infrastructure.audit.AuditWriter;
import dev.loyalty.platform.organizations.application.RoleReader;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class StaffIdentityService implements StaffPrincipalResolver, AdminAuthorization {

    private static final int KEY_VERSION = 1;

    private final JdbcClient jdbc;
    private final PasswordEncoder passwordEncoder;
    private final AuditWriter audit;
    private final RoleReader roles;
    private final Clock clock;
    private final byte[] totpKey;
    private final TransactionTemplate transactions;
    private volatile String dummyHash;

    public StaffIdentityService(
            JdbcClient jdbc,
            PasswordEncoder passwordEncoder,
            AuditWriter audit,
            @Lazy RoleReader roles,
            Clock clock,
            PlatformTransactionManager transactions,
            @Value("${app.security.totp-encryption-key:}") String totpKey) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.roles = roles;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactions);
        this.totpKey = decodeKey(totpKey);
    }

    @Transactional
    public RegisteredStaff register(String username, String password) {
        String normalized = StaffCredentials.normalizeUsername(username);
        StaffCredentials.requireNewPassword(password);
        UUID correlation = UUID.randomUUID();
        try {
            UUID id = jdbc.sql("""
                    insert into identity.staff_user (username_normalized, password_hash)
                    values (:username, :passwordHash)
                    returning id
                    """)
                    .param("username", normalized)
                    .param("passwordHash", passwordEncoder.encode(password))
                    .query(UUID.class)
                    .single();
            audit.append(null, id, "STAFF_REGISTERED", "STAFF_USER", id, correlation);
            return new RegisteredStaff(id, normalized, "ACTIVE");
        } catch (DataIntegrityViolationException ex) {
            throw DomainFailure.of(409, "USERNAME_TAKEN", "Username is already taken");
        }
    }

    public IssuedSession login(String username, String password) {
        StaffCredentials.requirePresentedPassword(password);
        LoginOutcome outcome = transactions.execute(status -> performLogin(username, password));
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        return outcome.session();
    }

    private LoginOutcome performLogin(String username, String password) {
        String normalized;
        try {
            normalized = StaffCredentials.normalizeUsername(username);
        } catch (DomainFailure ex) {
            passwordEncoder.matches(password, dummyPasswordHash());
            return LoginOutcome.fail(DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials"));
        }
        Optional<UserRow> locked = lockUser(normalized);
        if (locked.isEmpty()) {
            passwordEncoder.matches(password, dummyPasswordHash());
            audit.append(null, null, "SESSION_LOGIN_FAIL", "STAFF_USER", null, UUID.randomUUID());
            return LoginOutcome.fail(DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials"));
        }
        UserRow user = locked.get();
        boolean passwordMatches = passwordEncoder.matches(password, user.passwordHash());
        Instant now = clock.instant();
        if (!"ACTIVE".equals(user.status())) {
            audit.append(null, user.id(), "SESSION_LOGIN_FAIL", "STAFF_USER", user.id(), UUID.randomUUID());
            return LoginOutcome.fail(DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials"));
        }
        if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
            audit.append(null, user.id(), "SESSION_LOGIN_FAIL", "STAFF_USER", user.id(), UUID.randomUUID());
            return LoginOutcome.fail(DomainFailure.of(429, "RATE_LIMITED", "Login is temporarily locked"));
        }
        if (!passwordMatches) {
            int base = user.lockedUntil() == null ? user.failedLoginCount() : 0;
            int next = base + 1;
            Instant lockedUntil = next >= 5 ? now.plusSeconds(15 * 60) : null;
            jdbc.sql("""
                    update identity.staff_user
                    set failed_login_count = :failed, locked_until = :lockedUntil, updated_at = :now
                    where id = :id
                    """)
                    .param("failed", next)
                    .param("lockedUntil", offset(lockedUntil))
                    .param("now", offset(now))
                    .param("id", user.id())
                    .update();
            audit.append(null, user.id(), "SESSION_LOGIN_FAIL", "STAFF_USER", user.id(), UUID.randomUUID());
            if (next >= 5) {
                return LoginOutcome.fail(DomainFailure.of(429, "RATE_LIMITED", "Login is temporarily locked"));
            }
            return LoginOutcome.fail(DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials"));
        }
        jdbc.sql("""
                update identity.staff_user
                set failed_login_count = 0, locked_until = null, updated_at = :now
                where id = :id
                """)
                .param("now", offset(now))
                .param("id", user.id())
                .update();
        String token = OpaqueTokens.generate();
        byte[] digest = OpaqueTokens.sha256(token).orElseThrow();
        UUID correlation = UUID.randomUUID();
        SessionIssued issued = jdbc.sql("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (:userId, :digest, :createdAt, :createdAt + interval '8 hours')
                returning id, expires_at
                """)
                .param("userId", user.id())
                .param("digest", digest)
                .param("createdAt", offset(now))
                .query((rs, row) -> new SessionIssued(rs.getObject("id", UUID.class), rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .single();
        audit.append(null, user.id(), "SESSION_LOGIN_SUCCESS", "STAFF_SESSION", issued.id(), correlation);
        return LoginOutcome.success(new IssuedSession(token, issued.expiresAt()));
    }

    @Transactional
    public void logout(String token) {
        byte[] digest = OpaqueTokens.sha256(token).orElseThrow(StaffIdentityService::unauthenticated);
        Optional<LogoutRow> session = jdbc.sql("""
                select id, revoked_at from identity.staff_session where token_sha256 = :digest for update
                """)
                .param("digest", digest)
                .query((rs, row) -> new LogoutRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("revoked_at", OffsetDateTime.class) != null))
                .optional();
        if (session.isEmpty()) {
            throw unauthenticated();
        }
        if (!session.get().revoked()) {
            Instant now = clock.instant();
            jdbc.sql("""
                    update identity.staff_session
                    set revoked_at = :now
                    where id = :id and revoked_at is null
                    """)
                    .param("now", offset(now))
                    .param("id", session.get().id())
                    .update();
            jdbc.sql("""
                    update identity.admin_grant
                    set revoked_at = coalesce(revoked_at, :now)
                    where staff_session_id = :id
                    """)
                    .param("now", offset(now))
                    .param("id", session.get().id())
                    .update();
            audit.append(null, null, "SESSION_REVOKED", "STAFF_SESSION", session.get().id(), UUID.randomUUID());
        }
    }

    @Transactional
    public TotpEnrollment enroll(StaffPrincipal principal) {
        StaffPrincipal live = requireSession(principal.sessionId());
        byte[] key = requireTotpKey();
        Optional<String> state = jdbc.sql("select state from identity.mfa_totp where staff_user_id = :id for update")
                .param("id", live.staffUserId())
                .query(String.class)
                .optional();
        if (state.isPresent() && "ACTIVE".equals(state.get())) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "MFA is already active");
        }
        byte[] secret = new byte[20];
        new SecureRandom().nextBytes(secret);
        byte[] ciphertext = AesGcm.encrypt(key, secret);
        if (state.isEmpty()) {
            jdbc.sql("""
                    insert into identity.mfa_totp (staff_user_id, secret_ciphertext, encryption_key_version, state)
                    values (:id, :secret, :version, 'PENDING')
                    """)
                    .param("id", live.staffUserId())
                    .param("secret", ciphertext)
                    .param("version", KEY_VERSION)
                    .update();
        } else {
            jdbc.sql("""
                    update identity.mfa_totp
                    set secret_ciphertext = :secret, encryption_key_version = :version, state = 'PENDING',
                        confirmed_at = null, last_accepted_step = null
                    where staff_user_id = :id and state = 'PENDING'
                    """)
                    .param("secret", ciphertext)
                    .param("version", KEY_VERSION)
                    .param("id", live.staffUserId())
                    .update();
        }
        audit.append(null, live.staffUserId(), "TOTP_ENROLLED", "MFA_TOTP", live.staffUserId(), UUID.randomUUID());
        String encoded = Base32.encode(secret);
        String username = jdbc.sql("select username_normalized from identity.staff_user where id = :id")
                .param("id", live.staffUserId())
                .query(String.class)
                .single();
        String uri = "otpauth://totp/Loyalty:" + username
                + "?secret=" + encoded
                + "&issuer=Loyalty&algorithm=SHA1&digits=6&period=30";
        return new TotpEnrollment(encoded, uri);
    }

    @Transactional
    public void confirmTotp(StaffPrincipal principal, String code) {
        acceptStep(requireSession(principal.sessionId()), code, true);
        audit.append(null, principal.staffUserId(), "TOTP_CONFIRMED", "MFA_TOTP", principal.staffUserId(), UUID.randomUUID());
    }

    @Transactional
    public IssuedGrant issueGrant(StaffPrincipal principal, String scopeType, UUID organizationId, String code) {
        StaffPrincipal live = requireSession(principal.sessionId());
        if ("ORGANIZATION".equals(scopeType)) {
            if (organizationId == null) {
                throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            }
            lockOrganization(organizationId);
            if ("SUSPENDED".equals(approvalStatus(organizationId))) {
                throw DomainFailure.of(403, "ORGANIZATION_SUSPENDED", "Organization is suspended");
            }
            acceptStep(live, code, false);
            if (!roles.hasActiveAdmin(organizationId, live.staffUserId())) {
                throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
            }
        } else if ("PLATFORM".equals(scopeType)) {
            if (organizationId != null) {
                throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            }
            acceptStep(live, code, false);
            Integer active = jdbc.sql("""
                    select count(*) from identity.platform_role
                    where staff_user_id = :id and status = 'ACTIVE'
                    """)
                    .param("id", live.staffUserId())
                    .query(Integer.class)
                    .single();
            if (active == 0) {
                throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
            }
        } else {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        String token = OpaqueTokens.generate();
        Instant now = clock.instant();
        Instant expires = jdbc.sql("""
                insert into identity.admin_grant
                    (staff_session_id, token_sha256, scope_type, organization_id, created_at, expires_at)
                values
                    (:sessionId, :digest, :scopeType, :organizationId, :createdAt, :createdAt + interval '10 minutes')
                returning expires_at
                """)
                .param("sessionId", live.sessionId())
                .param("digest", OpaqueTokens.sha256(token).orElseThrow())
                .param("scopeType", scopeType)
                .param("organizationId", organizationId)
                .param("createdAt", offset(now))
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class).toInstant())
                .single();
        audit.append(organizationId, live.staffUserId(), "ADMIN_GRANT_ISSUED", "ADMIN_GRANT", live.sessionId(), UUID.randomUUID());
        return new IssuedGrant(token, expires);
    }

    @Override
    @Transactional
    public StaffPrincipal requireBearer(String token) {
        return requireToken(token, true);
    }

    @Override
    @Transactional(readOnly = true)
    public StaffPrincipal requireSession(UUID sessionId) {
        Optional<StaffPrincipal> principal = jdbc.sql("""
                select s.id as session_id, s.staff_user_id
                from identity.staff_session s
                join identity.staff_user u on u.id = s.staff_user_id
                where s.id = :id
                  and s.revoked_at is null
                  and s.expires_at > :now
                  and u.status = 'ACTIVE'
                """)
                .param("id", sessionId)
                .param("now", offset(clock.instant()))
                .query((rs, row) -> new StaffPrincipal(rs.getObject("staff_user_id", UUID.class), rs.getObject("session_id", UUID.class)))
                .optional();
        return principal.orElseThrow(StaffIdentityService::unauthenticated);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<StaffPrincipal> findForLogout(String token) {
        Optional<byte[]> digest = OpaqueTokens.sha256(token);
        if (digest.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                select id, staff_user_id from identity.staff_session where token_sha256 = :digest
                """)
                .param("digest", digest.get())
                .query((rs, row) -> new StaffPrincipal(rs.getObject("staff_user_id", UUID.class), rs.getObject("id", UUID.class)))
                .optional();
    }

    @Override
    @Transactional
    public void requireOrganizationGrant(StaffPrincipal principal, UUID organizationId, String grantToken) {
        requireSession(principal.sessionId());
        GrantRow grant = loadGrant(grantToken);
        if (!principal.sessionId().equals(grant.sessionId())
                || !"ORGANIZATION".equals(grant.scopeType())
                || !organizationId.equals(grant.organizationId())
                || grant.revokedAt() != null
                || !grant.expiresAt().isAfter(clock.instant())) {
            throw DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required");
        }
        lockOrganization(organizationId);
        if ("SUSPENDED".equals(approvalStatus(organizationId))) {
            throw DomainFailure.of(403, "ORGANIZATION_SUSPENDED", "Organization is suspended");
        }
        if (!roles.hasActiveAdmin(organizationId, principal.staffUserId())) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public void requirePlatformGrant(StaffPrincipal principal, String grantToken) {
        requireSession(principal.sessionId());
        GrantRow grant = loadGrant(grantToken);
        if (!principal.sessionId().equals(grant.sessionId())
                || !"PLATFORM".equals(grant.scopeType())
                || grant.organizationId() != null
                || grant.revokedAt() != null
                || !grant.expiresAt().isAfter(clock.instant())) {
            throw DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required");
        }
        Integer active = jdbc.sql("""
                select count(*) from identity.platform_role
                where staff_user_id = :id and status = 'ACTIVE'
                """)
                .param("id", principal.staffUserId())
                .query(Integer.class)
                .single();
        if (active == 0) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
    }

    private StaffPrincipal requireToken(String token, boolean activeOnly) {
        Optional<byte[]> digest = OpaqueTokens.sha256(token);
        if (digest.isEmpty()) {
            throw unauthenticated();
        }
        Optional<StaffPrincipal> principal = jdbc.sql("""
                select s.id as session_id, s.staff_user_id
                from identity.staff_session s
                join identity.staff_user u on u.id = s.staff_user_id
                where s.token_sha256 = :digest
                  and s.revoked_at is null
                  and s.expires_at > :now
                  and u.status = 'ACTIVE'
                """)
                .param("digest", digest.get())
                .param("now", offset(clock.instant()))
                .query((rs, row) -> new StaffPrincipal(rs.getObject("staff_user_id", UUID.class), rs.getObject("session_id", UUID.class)))
                .optional();
        if (principal.isEmpty() || !activeOnly) {
            throw unauthenticated();
        }
        return principal.get();
    }

    private void acceptStep(StaffPrincipal principal, String code, boolean confirming) {
        if (code == null || !code.matches("\\d{6}")) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        TotpRow row = jdbc.sql("""
                select secret_ciphertext, encryption_key_version, state, last_accepted_step
                from identity.mfa_totp
                where staff_user_id = :id
                for update
                """)
                .param("id", principal.staffUserId())
                .query((rs, n) -> new TotpRow(
                        rs.getBytes("secret_ciphertext"),
                        rs.getInt("encryption_key_version"),
                        rs.getString("state"),
                        (Long) rs.getObject("last_accepted_step")))
                .optional()
                .orElseThrow(() -> DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required"));
        if (!confirming && !"ACTIVE".equals(row.state())) {
            throw DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required");
        }
        byte[] key = requireTotpKey();
        if (row.keyVersion() != KEY_VERSION) {
            throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "MFA is unavailable");
        }
        byte[] secret = AesGcm.decrypt(key, row.ciphertext());
        long nowStep = TotpCodes.step(clock.instant());
        Long matched = null;
        for (long step = nowStep - 1; step <= nowStep + 1; step++) {
            if (TotpCodes.matches(TotpCodes.code(secret, step), code)) {
                matched = step;
            }
        }
        if (matched == null) {
            throw DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials");
        }
        if (confirming && "ACTIVE".equals(row.state())) {
            if (row.lastAcceptedStep() != null && matched <= row.lastAcceptedStep()) {
                throw DomainFailure.of(409, "TOTP_REPLAY", "TOTP code was already used");
            }
            throw DomainFailure.of(409, "STATE_CONFLICT", "MFA is already active");
        }
        int updated = jdbc.sql("""
                update identity.mfa_totp
                set last_accepted_step = :step,
                    state = case when :confirming then 'ACTIVE' else state end,
                    confirmed_at = case when :confirming then coalesce(confirmed_at, :now) else confirmed_at end
                where staff_user_id = :id
                  and (last_accepted_step is null or last_accepted_step < :step)
                """)
                .param("step", matched)
                .param("confirming", confirming)
                .param("now", offset(clock.instant()))
                .param("id", principal.staffUserId())
                .update();
        if (updated != 1) {
            throw DomainFailure.of(409, "TOTP_REPLAY", "TOTP code was already used");
        }
    }

    private GrantRow loadGrant(String grantToken) {
        byte[] digest = OpaqueTokens.sha256(grantToken).orElseThrow(() -> DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required"));
        return jdbc.sql("""
                select staff_session_id, scope_type, organization_id, expires_at, revoked_at
                from identity.admin_grant
                where token_sha256 = :digest
                """)
                .param("digest", digest)
                .query((rs, row) -> new GrantRow(
                        rs.getObject("staff_session_id", UUID.class),
                        rs.getString("scope_type"),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("revoked_at", OffsetDateTime.class) == null
                                ? null
                                : rs.getObject("revoked_at", OffsetDateTime.class).toInstant()))
                .optional()
                .orElseThrow(() -> DomainFailure.of(403, "MFA_REQUIRED", "Admin grant is required"));
    }

    private Optional<UserRow> lockUser(String username) {
        return jdbc.sql("""
                select id, password_hash, status, failed_login_count, locked_until
                from identity.staff_user
                where username_normalized = :username
                for update
                """)
                .param("username", username)
                .query((rs, row) -> new UserRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("password_hash"),
                        rs.getString("status"),
                        rs.getInt("failed_login_count"),
                        rs.getObject("locked_until", OffsetDateTime.class) == null
                                ? null
                                : rs.getObject("locked_until", OffsetDateTime.class).toInstant()))
                .optional();
    }

    private void lockOrganization(UUID organizationId) {
        Optional<UUID> id = jdbc.sql("select id from organizations.organization where id = :id for update")
                .param("id", organizationId)
                .query(UUID.class)
                .optional();
        if (id.isEmpty()) {
            throw DomainFailure.of(404, "NOT_FOUND", "Resource was not found");
        }
    }

    private String approvalStatus(UUID organizationId) {
        return jdbc.sql("select approval_status from organizations.organization where id = :id")
                .param("id", organizationId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Resource was not found"));
    }

    private byte[] requireTotpKey() {
        if (totpKey == null) {
            throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "MFA is unavailable");
        }
        return totpKey;
    }

    private String dummyPasswordHash() {
        String current = dummyHash;
        if (current == null) {
            synchronized (this) {
                if (dummyHash == null) {
                    dummyHash = passwordEncoder.encode("dummy-not-a-password");
                }
                current = dummyHash;
            }
        }
        return current;
    }

    private static byte[] decodeKey(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(configured);
        } catch (IllegalArgumentException ex) {
            return null;
        }
        if (key.length != 32) {
            return null;
        }
        return key;
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static DomainFailure unauthenticated() {
        return DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
    }

    public record RegisteredStaff(UUID staffUserId, String username, String status) {
    }

    public record IssuedSession(String accessToken, Instant expiresAt) {
    }

    public record TotpEnrollment(String secret, String provisioningUri) {
    }

    public record IssuedGrant(String adminGrant, Instant expiresAt) {
    }

    private record LoginOutcome(IssuedSession session, DomainFailure failure) {
        static LoginOutcome success(IssuedSession session) {
            return new LoginOutcome(session, null);
        }

        static LoginOutcome fail(DomainFailure failure) {
            return new LoginOutcome(null, failure);
        }
    }

    private record LogoutRow(UUID id, boolean revoked) {
    }

    private record UserRow(UUID id, String passwordHash, String status, int failedLoginCount, Instant lockedUntil) {
    }

    private record SessionIssued(UUID id, Instant expiresAt) {
    }

    private record TotpRow(byte[] ciphertext, int keyVersion, String state, Long lastAcceptedStep) {
    }

    private record GrantRow(UUID sessionId, String scopeType, UUID organizationId, Instant expiresAt, Instant revokedAt) {
    }
}
