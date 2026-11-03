package dev.loyalty.platform.customer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class CustomerCredentialStore {

    private final JdbcClient jdbc;

    public CustomerCredentialStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Enrollment> lockEnrollment(String code) {
        return jdbc.sql("""
                select e.organization_id, e.registration_enabled, o.approval_status, o.display_name
                from customers.organization_enrollment e
                join organizations.organization o on o.id = e.organization_id
                where e.code = :code
                for update of o
                """)
                .param("code", code)
                .query((rs, row) -> new Enrollment(
                        rs.getObject("organization_id", UUID.class),
                        rs.getBoolean("registration_enabled"),
                        rs.getString("approval_status"),
                        rs.getString("display_name")))
                .optional();
    }

    public Optional<Enrollment> findEnrollment(String code) {
        return jdbc.sql("""
                select e.organization_id, e.registration_enabled, o.approval_status, o.display_name
                from customers.organization_enrollment e
                join organizations.organization o on o.id = e.organization_id
                where e.code = :code
                """)
                .param("code", code)
                .query((rs, row) -> new Enrollment(
                        rs.getObject("organization_id", UUID.class),
                        rs.getBoolean("registration_enabled"),
                        rs.getString("approval_status"),
                        rs.getString("display_name")))
                .optional();
    }

    public void insertCustomer(UUID customerId) {
        jdbc.sql("insert into customers.customer (id, status) values (:id, 'ACTIVE')")
                .param("id", customerId)
                .update();
    }

    public void insertMembership(UUID membershipId, UUID organizationId, UUID customerId) {
        jdbc.sql("""
                insert into customers.membership (id, organization_id, customer_id, state)
                values (:id, :organization, :customer, 'ACTIVE')
                """)
                .param("id", membershipId)
                .param("organization", organizationId)
                .param("customer", customerId)
                .update();
    }

    public void insertClaim(UUID claimId, UUID customerId, UUID organizationId, byte[] hmac, byte[] ciphertext) {
        jdbc.sql("""
                insert into customers.unverified_contact_claim
                    (id, customer_id, organization_id, phone_lookup_hmac, phone_ciphertext,
                     phone_crypto_key_version, verification_state)
                values (:id, :customer, :organization, :hmac, :ciphertext, 1, 'UNVERIFIED')
                """)
                .param("id", claimId)
                .param("customer", customerId)
                .param("organization", organizationId)
                .param("hmac", hmac)
                .param("ciphertext", ciphertext)
                .update();
    }

    public void insertConsent(UUID customerId, Instant acceptedAt) {
        jdbc.sql("""
                insert into customers.registration_consent (customer_id, accepted_at)
                values (:customer, :accepted)
                """)
                .param("customer", customerId)
                .param("accepted", offset(acceptedAt))
                .update();
    }

    public void insertSession(
            UUID id, UUID customerId, UUID organizationId, UUID membershipId, byte[] hash, Instant created, Instant expires) {
        jdbc.sql("""
                insert into customers.customer_session
                    (id, customer_id, organization_id, membership_id, verifier_hash, created_at, expires_at)
                values (:id, :customer, :organization, :membership, :hash, :created, :expires)
                """)
                .param("id", id)
                .param("customer", customerId)
                .param("organization", organizationId)
                .param("membership", membershipId)
                .param("hash", hash)
                .param("created", offset(created))
                .param("expires", offset(expires))
                .update();
    }

    public void insertDevice(
            UUID id, UUID customerId, UUID organizationId, UUID membershipId,
            byte[] hash, Instant issued, Instant idle, Instant absolute) {
        jdbc.sql("""
                insert into customers.trusted_device_grant
                    (id, customer_id, organization_id, membership_id, verifier_hash,
                     issued_at, last_used_at, idle_expires_at, absolute_expires_at)
                values (:id, :customer, :organization, :membership, :hash, :issued, :issued, :idle, :absolute)
                """)
                .param("id", id)
                .param("customer", customerId)
                .param("organization", organizationId)
                .param("membership", membershipId)
                .param("hash", hash)
                .param("issued", offset(issued))
                .param("idle", offset(idle))
                .param("absolute", offset(absolute))
                .update();
    }

    public void insertRecovery(UUID id, UUID customerId, byte[] hash, Instant created) {
        jdbc.sql("""
                insert into customers.recovery_code (id, customer_id, verifier_hash, created_at)
                values (:id, :customer, :hash, :created)
                """)
                .param("id", id)
                .param("customer", customerId)
                .param("hash", hash)
                .param("created", offset(created))
                .update();
    }

    public Optional<UUID> customerOfSession(byte[] hash) {
        return jdbc.sql("select customer_id from customers.customer_session where verifier_hash = :hash")
                .param("hash", hash)
                .query(UUID.class)
                .optional();
    }

    public Optional<UUID> customerOfDevice(byte[] hash) {
        return jdbc.sql("select customer_id from customers.trusted_device_grant where verifier_hash = :hash")
                .param("hash", hash)
                .query(UUID.class)
                .optional();
    }

    public Optional<UUID> customerOfRecovery(byte[] hash) {
        return jdbc.sql("select customer_id from customers.recovery_code where verifier_hash = :hash")
                .param("hash", hash)
                .query(UUID.class)
                .optional();
    }

    /**
     * Customer row is the lifecycle boundary for refresh, logout, and recovery.
     * Callers acquire it before any credential row.
     */
    public void lockCustomer(UUID customerId) {
        jdbc.sql("select id from customers.customer where id = :id for update")
                .param("id", customerId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Wall clock after the caller holds its locks. {@code now()} is frozen at
     * transaction start and stays stale while a lock wait is in progress.
     */
    public Instant clockTimestamp() {
        return jdbc.sql("select clock_timestamp() as clock")
                .query((rs, row) -> rs.getObject("clock", OffsetDateTime.class).toInstant())
                .single();
    }

    public Optional<SessionRow> findSession(byte[] hash) {
        return jdbc.sql("""
                select id, customer_id, organization_id, membership_id, expires_at, revoked_at
                from customers.customer_session
                where verifier_hash = :hash
                """)
                .param("hash", hash)
                .query((rs, row) -> new SessionRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        instant(rs.getObject("revoked_at", OffsetDateTime.class))))
                .optional();
    }

    public Optional<DeviceGrant> lockDevice(byte[] hash) {
        return jdbc.sql("""
                select id, customer_id, organization_id, membership_id, issued_at, idle_expires_at,
                       absolute_expires_at, revoked_at, replaced_by, grace_until
                from customers.trusted_device_grant
                where verifier_hash = :hash
                for update
                """)
                .param("hash", hash)
                .query((rs, row) -> device(rs))
                .optional();
    }

    public Optional<DeviceGrant> lockDeviceById(UUID id) {
        return jdbc.sql("""
                select id, customer_id, organization_id, membership_id, issued_at, idle_expires_at,
                       absolute_expires_at, revoked_at, replaced_by, grace_until
                from customers.trusted_device_grant
                where id = :id
                for update
                """)
                .param("id", id)
                .query((rs, row) -> device(rs))
                .optional();
    }

    public int markRotated(UUID id, UUID successor, Instant now, Instant graceUntil) {
        return jdbc.sql("""
                update customers.trusted_device_grant
                set revoked_at = :now, replaced_by = :successor, grace_until = :grace, last_used_at = :now
                where id = :id and revoked_at is null
                """)
                .param("now", offset(now))
                .param("successor", successor)
                .param("grace", offset(graceUntil))
                .param("id", id)
                .update();
    }

    public void revokeDevice(UUID id, Instant now) {
        jdbc.sql("""
                update customers.trusted_device_grant
                set revoked_at = :now
                where id = :id and revoked_at is null
                """)
                .param("now", offset(now))
                .param("id", id)
                .update();
    }

    public void revokeSessionHash(byte[] hash, Instant now) {
        if (hash == null) {
            return;
        }
        jdbc.sql("""
                update customers.customer_session
                set revoked_at = :now
                where verifier_hash = :hash and revoked_at is null
                """)
                .param("now", offset(now))
                .param("hash", hash)
                .update();
        revokePresentationsForSessionHash(hash, now);
    }

    public void revokeDeviceHash(byte[] hash, Instant now) {
        if (hash == null) {
            return;
        }
        jdbc.sql("""
                update customers.trusted_device_grant
                set revoked_at = :now, grace_until = null
                where verifier_hash = :hash and revoked_at is null
                """)
                .param("now", offset(now))
                .param("hash", hash)
                .update();
    }

    public void revokeSessions(UUID customerId, Instant now) {
        jdbc.sql("""
                update customers.customer_session
                set revoked_at = :now
                where customer_id = :customer and revoked_at is null
                """)
                .param("now", offset(now))
                .param("customer", customerId)
                .update();
        revokePresentationsForCustomer(customerId, now);
    }

    /**
     * Logout and recovery already hold the customer row. QR for those sessions
     * is revoked in the same transaction and does not touch another customer's rows.
     */
    public void revokePresentationsForCustomer(UUID customerId, Instant now) {
        jdbc.sql("""
                update customers.customer_qr_presentation
                set revoked_at = :now
                where customer_id = :customer
                  and revoked_at is null
                  and consumed_at is null
                """)
                .param("now", offset(now))
                .param("customer", customerId)
                .update();
    }

    /**
     * Device refresh may leave an older session expired. QR for that session stops
     * here. A different session that is still inside its window keeps its own QR.
     */
    public void revokePresentationsOfUnusableSessions(UUID customerId, Instant now) {
        jdbc.sql("""
                update customers.customer_qr_presentation as qr
                set revoked_at = :now
                from customers.customer_session as session
                where qr.customer_session_id = session.id
                  and session.customer_id = :customer
                  and qr.revoked_at is null
                  and qr.consumed_at is null
                  and (session.revoked_at is not null or session.expires_at <= :now)
                """)
                .param("now", offset(now))
                .param("customer", customerId)
                .update();
    }

    private void revokePresentationsForSessionHash(byte[] hash, Instant now) {
        jdbc.sql("""
                update customers.customer_qr_presentation as qr
                set revoked_at = :now
                from customers.customer_session as session
                where qr.customer_session_id = session.id
                  and session.verifier_hash = :hash
                  and qr.revoked_at is null
                  and qr.consumed_at is null
                """)
                .param("now", offset(now))
                .param("hash", hash)
                .update();
    }

    public List<byte[]> revokeChain(byte[] hash, Instant now) {
        if (hash == null) {
            return List.of();
        }
        return jdbc.sql("""
                with recursive chain as (
                    select id, replaced_by
                    from customers.trusted_device_grant
                    where verifier_hash = :hash
                    union
                    select g.id, g.replaced_by
                    from customers.trusted_device_grant g
                    join chain c on g.id = c.replaced_by or g.replaced_by = c.id
                )
                update customers.trusted_device_grant as device
                set revoked_at = coalesce(device.revoked_at, :now), grace_until = null
                from chain
                where device.id = chain.id
                  and (device.revoked_at is null or device.grace_until is not null)
                returning device.verifier_hash
                """)
                .param("hash", hash)
                .param("now", offset(now))
                .query((rs, row) -> rs.getBytes("verifier_hash"))
                .list();
    }

    public List<byte[]> revokeAll(UUID customerId, Instant now) {
        revokeSessions(customerId, now);
        return jdbc.sql("""
                update customers.trusted_device_grant
                set revoked_at = coalesce(revoked_at, :now), grace_until = null
                where customer_id = :customer
                  and (revoked_at is null or grace_until is not null)
                returning verifier_hash
                """)
                .param("now", offset(now))
                .param("customer", customerId)
                .query((rs, row) -> rs.getBytes("verifier_hash"))
                .list();
    }

    public Optional<CardSubject> eligible(UUID customerId, UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select c.status, o.approval_status
                from customers.customer c
                join customers.membership m on m.customer_id = c.id
                join organizations.organization o on o.id = m.organization_id
                where c.id = :customer and m.id = :membership and m.organization_id = :organization
                """)
                .param("customer", customerId)
                .param("membership", membershipId)
                .param("organization", organizationId)
                .query((rs, row) -> "ACTIVE".equals(rs.getString("status"))
                        && "APPROVED".equals(rs.getString("approval_status")))
                .optional()
                .filter(Boolean::booleanValue)
                .map(ok -> new CardSubject(organizationId, membershipId));
    }

    public Optional<CardSubject> membershipFor(UUID customerId) {
        return jdbc.sql("""
                select m.organization_id, m.id
                from customers.membership m
                join customers.customer c on c.id = m.customer_id
                join organizations.organization o on o.id = m.organization_id
                where m.customer_id = :customer
                  and c.status = 'ACTIVE'
                  and o.approval_status = 'APPROVED'
                order by m.joined_at desc
                limit 1
                """)
                .param("customer", customerId)
                .query((rs, row) -> new CardSubject(
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("id", UUID.class)))
                .optional();
    }

    public Optional<RecoveryRow> lockRecovery(byte[] hash) {
        return jdbc.sql("""
                select id, customer_id, consumed_at
                from customers.recovery_code
                where verifier_hash = :hash
                for update
                """)
                .param("hash", hash)
                .query((rs, row) -> new RecoveryRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        instant(rs.getObject("consumed_at", OffsetDateTime.class))))
                .optional();
    }

    public int consumeRecovery(UUID id, Instant now) {
        return jdbc.sql("""
                update customers.recovery_code
                set consumed_at = :now
                where id = :id and consumed_at is null
                """)
                .param("now", offset(now))
                .param("id", id)
                .update();
    }

    public int recentFailures(byte[] ipHmac, Instant since) {
        Integer count = jdbc.sql("""
                select count(*) from customers.recovery_attempt
                where ip_hmac = :ip and outcome = 'FAIL' and occurred_at > :since
                """)
                .param("ip", ipHmac)
                .param("since", offset(since))
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public void recordAttempt(byte[] ipHmac, String outcome) {
        jdbc.sql("""
                insert into customers.recovery_attempt (id, ip_hmac, outcome)
                values (:id, :ip, :outcome)
                """)
                .param("id", UUID.randomUUID())
                .param("ip", ipHmac)
                .param("outcome", outcome)
                .update();
    }

    public void event(UUID organizationId, UUID customerId, String action) {
        jdbc.sql("""
                insert into customers.customer_security_event (id, organization_id, customer_id, action)
                values (:id, :organization, :customer, :action)
                """)
                .param("id", UUID.randomUUID())
                .param("organization", organizationId)
                .param("customer", customerId)
                .param("action", action)
                .update();
    }

    private static DeviceGrant device(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new DeviceGrant(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("organization_id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getObject("issued_at", OffsetDateTime.class).toInstant(),
                rs.getObject("idle_expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("absolute_expires_at", OffsetDateTime.class).toInstant(),
                instant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getObject("replaced_by", UUID.class),
                instant(rs.getObject("grace_until", OffsetDateTime.class)));
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    public record Enrollment(UUID organizationId, boolean registrationEnabled, String approvalStatus, String displayName) {
        public boolean open() {
            return registrationEnabled && "APPROVED".equals(approvalStatus);
        }
    }

    public record SessionRow(
            UUID id, UUID customerId, UUID organizationId, UUID membershipId, Instant expiresAt, Instant revokedAt) {
    }

    public record DeviceGrant(
            UUID id,
            UUID customerId,
            UUID organizationId,
            UUID membershipId,
            Instant issuedAt,
            Instant idleExpiresAt,
            Instant absoluteExpiresAt,
            Instant revokedAt,
            UUID replacedBy,
            Instant graceUntil) {
    }

    public record RecoveryRow(UUID id, UUID customerId, Instant consumedAt) {
    }
}
