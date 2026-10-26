package dev.loyalty.platform.customerqr;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * QR rows are locked only after {@code customers.customer} is locked.
 * This store does not lock organization, location, membership, or staff-role rows:
 * those locks are taken earlier by MemberContext and would deadlock with the customer lock.
 */
@Component
class CustomerQrStore {

    private final JdbcClient jdbc;

    CustomerQrStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<UUID> customerOfToken(byte[] hash) {
        return jdbc.sql("""
                select customer_id from customers.customer_qr_presentation where token_hash = :hash
                """)
                .param("hash", hash)
                .query(UUID.class)
                .optional();
    }

    Optional<Presentation> lockPresentation(byte[] hash) {
        return jdbc.sql("""
                select presentation_id, organization_id, customer_id, membership_id, customer_session_id,
                       issued_at, expires_at, consumed_at, revoked_at
                from customers.customer_qr_presentation
                where token_hash = :hash
                for update
                """)
                .param("hash", hash)
                .query((rs, row) -> new Presentation(
                        rs.getObject("presentation_id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("customer_session_id", UUID.class),
                        instant(rs.getObject("issued_at", OffsetDateTime.class)),
                        instant(rs.getObject("expires_at", OffsetDateTime.class)),
                        instant(rs.getObject("consumed_at", OffsetDateTime.class)),
                        instant(rs.getObject("revoked_at", OffsetDateTime.class))))
                .optional();
    }

    Optional<SessionState> lockSession(UUID sessionId) {
        return jdbc.sql("""
                select id, customer_id, organization_id, membership_id, expires_at, revoked_at
                from customers.customer_session
                where id = :id
                for update
                """)
                .param("id", sessionId)
                .query((rs, row) -> new SessionState(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        instant(rs.getObject("expires_at", OffsetDateTime.class)),
                        instant(rs.getObject("revoked_at", OffsetDateTime.class))))
                .optional();
    }

    Optional<SessionState> lockSessionByHash(byte[] hash) {
        return jdbc.sql("""
                select id, customer_id, organization_id, membership_id, expires_at, revoked_at
                from customers.customer_session
                where verifier_hash = :hash
                for update
                """)
                .param("hash", hash)
                .query((rs, row) -> new SessionState(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        instant(rs.getObject("expires_at", OffsetDateTime.class)),
                        instant(rs.getObject("revoked_at", OffsetDateTime.class))))
                .optional();
    }

    void lockStaffSession(UUID sessionId) {
        jdbc.sql("select id from identity.staff_session where id = :id for update")
                .param("id", sessionId)
                .query(UUID.class)
                .optional();
    }

    void revokeActive(UUID sessionId, Instant now) {
        jdbc.sql("""
                update customers.customer_qr_presentation
                set revoked_at = :now
                where customer_session_id = :session
                  and consumed_at is null
                  and revoked_at is null
                """)
                .param("now", offset(now))
                .param("session", sessionId)
                .update();
    }

    void insert(
            UUID presentationId,
            SessionState session,
            byte[] tokenHash,
            Instant issuedAt,
            Instant expiresAt) {
        jdbc.sql("""
                insert into customers.customer_qr_presentation (
                    presentation_id, organization_id, customer_id, membership_id, customer_session_id,
                    token_hash, issued_at, expires_at)
                values (
                    :id, :organization, :customer, :membership, :session,
                    :hash, :issued, :expires)
                """)
                .param("id", presentationId)
                .param("organization", session.organizationId())
                .param("customer", session.customerId())
                .param("membership", session.membershipId())
                .param("session", session.id())
                .param("hash", tokenHash)
                .param("issued", offset(issuedAt))
                .param("expires", offset(expiresAt))
                .update();
    }

    /**
     * Single-row conditional update. A concurrent consume updates zero rows.
     * The caller must already hold the presentation row.
     */
    int consume(UUID presentationId, UUID staffSessionId, UUID locationId, Instant now) {
        return jdbc.sql("""
                update customers.customer_qr_presentation
                set consumed_at = :now,
                    consumed_by_staff_session_id = :staff,
                    consumed_at_location_id = :location
                where presentation_id = :id
                  and consumed_at is null
                  and revoked_at is null
                  and expires_at > :now
                """)
                .param("now", offset(now))
                .param("staff", staffSessionId)
                .param("location", locationId)
                .param("id", presentationId)
                .update();
    }

    /**
     * Empty when this session has never issued a QR. {@code max(issued_at)} is a SQL NULL
     * in that case, and JdbcClient rejects a null mapped value, so the lookup is a limited row.
     */
    Optional<Instant> latestIssuedAt(UUID sessionId) {
        List<Instant> latest = jdbc.sql("""
                select issued_at
                from customers.customer_qr_presentation
                where customer_session_id = :session
                order by issued_at desc
                limit 1
                """)
                .param("session", sessionId)
                .query((rs, row) -> instant(rs.getObject("issued_at", OffsetDateTime.class)))
                .list();
        return latest.isEmpty() || latest.get(0) == null ? Optional.empty() : Optional.of(latest.get(0));
    }

    int issuedSince(UUID sessionId, Instant since) {
        Integer count = jdbc.sql("""
                select count(*) from customers.customer_qr_presentation
                where customer_session_id = :session and issued_at > :since
                """)
                .param("session", sessionId)
                .param("since", offset(since))
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    boolean membershipAcceptsIdentification(UUID organizationId, UUID customerId, UUID membershipId) {
        Boolean ok = jdbc.sql("""
                select m.state = 'ACTIVE'
                   and c.status = 'ACTIVE'
                   and o.approval_status = 'APPROVED'
                from customers.membership m
                join customers.customer c on c.id = m.customer_id
                join organizations.organization o on o.id = m.organization_id
                where m.organization_id = :organization
                  and m.id = :membership
                  and m.customer_id = :customer
                """)
                .param("organization", organizationId)
                .param("membership", membershipId)
                .param("customer", customerId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Plain reads. Staff-role and location-assignment rows are not locked, matching
     * the limit already accepted for concurrent permission revocation in B2.
     */
    boolean staffCanScan(UUID staffUserId, UUID staffSessionId, UUID organizationId, UUID locationId, Instant now) {
        Boolean ok = jdbc.sql("""
                select s.expires_at > :now
                   and s.revoked_at is null
                   and u.status = 'ACTIVE'
                   and o.approval_status = 'APPROVED'
                   and l.lifecycle_status = 'ACTIVE'
                   and sr.status = 'ACTIVE'
                   and la.status = 'ACTIVE'
                from identity.staff_session s
                join identity.staff_user u on u.id = s.staff_user_id
                join organizations.organization o on o.id = :organization
                join organizations.location l
                  on l.id = :location and l.organization_id = o.id
                join organizations.staff_role sr
                  on sr.organization_id = o.id
                 and sr.staff_user_id = s.staff_user_id
                 and sr.role = 'BARISTA'
                join organizations.location_assignment la
                  on la.organization_id = o.id
                 and la.staff_user_id = s.staff_user_id
                 and la.location_id = l.id
                 and la.role = 'BARISTA'
                where s.id = :session
                  and s.staff_user_id = :staff
                """)
                .param("now", offset(now))
                .param("organization", organizationId)
                .param("location", locationId)
                .param("session", staffSessionId)
                .param("staff", staffUserId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
        return Boolean.TRUE.equals(ok);
    }

    List<AssignedLocation> assignedLocations(UUID staffUserId) {
        return jdbc.sql("""
                select l.id, o.display_name, l.name
                from organizations.location_assignment la
                join organizations.location l
                  on l.organization_id = la.organization_id and l.id = la.location_id
                join organizations.organization o on o.id = la.organization_id
                join organizations.staff_role sr
                  on sr.organization_id = la.organization_id
                 and sr.staff_user_id = la.staff_user_id
                 and sr.role = 'BARISTA'
                 and sr.status = 'ACTIVE'
                where la.staff_user_id = :staff
                  and la.role = 'BARISTA'
                  and la.status = 'ACTIVE'
                  and l.lifecycle_status = 'ACTIVE'
                  and o.approval_status = 'APPROVED'
                order by o.display_name, l.name, l.id
                """)
                .param("staff", staffUserId)
                .query((rs, row) -> new AssignedLocation(
                        rs.getObject("id", UUID.class),
                        rs.getString("display_name") + " · " + rs.getString("name")))
                .list();
    }

    Optional<String> organizationName(UUID organizationId) {
        return jdbc.sql("select display_name from organizations.organization where id = :id")
                .param("id", organizationId)
                .query(String.class)
                .optional();
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    record Presentation(
            UUID id,
            UUID organizationId,
            UUID customerId,
            UUID membershipId,
            UUID sessionId,
            Instant issuedAt,
            Instant expiresAt,
            Instant consumedAt,
            Instant revokedAt) {
    }

    record AssignedLocation(UUID id, String label) {
    }

    record SessionState(
            UUID id,
            UUID customerId,
            UUID organizationId,
            UUID membershipId,
            Instant expiresAt,
            Instant revokedAt) {
    }
}
