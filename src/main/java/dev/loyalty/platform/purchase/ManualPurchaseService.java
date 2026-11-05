package dev.loyalty.platform.purchase;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import javax.sql.DataSource;

import dev.loyalty.platform.customerqr.PurchaseScanOpener;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.loyalty.api.LoyaltyCommandService;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.webcard.LocalDemoFixture;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Staff-attested purchase permission and the one financial commit that spends it.
 *
 * <p>Opening an authorization joins the QR consume transaction. Confirming one does not.
 * Loyalty Core refuses an ambient transaction, so confirm holds its locks on a raw
 * connection and calls {@link LoyaltyCommandService} only after those checks. The locks
 * are {@code purchase_authorization}, {@code staff_session}, {@code staff_browser_session},
 * then {@code manual_purchase_policy}. Core then takes its own share locks. Those sets
 * do not overlap, so confirm does not invert the password-reset or eligibility order.
 *
 * <p>A stamp receipt always submits {@code paidCoffeeUnits = 1}. The barista types the
 * money amount, never the number of stamps. The core applies the program threshold.
 * Points redemption is not part of this flow.
 */
@Service
public class ManualPurchaseService implements PurchaseScanOpener {

    static final int STAMP_UNITS_PER_RECEIPT = 1;

    private final JdbcClient jdbc;
    private final DataSource dataSource;
    private final LoyaltyCommandService loyalty;
    private final ManualPurchaseProperties properties;

    public ManualPurchaseService(
            JdbcClient jdbc,
            DataSource dataSource,
            LoyaltyCommandService loyalty,
            ManualPurchaseProperties properties) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.loyalty = loyalty;
        this.properties = properties;
    }

    @Override
    public Opened open(
            StaffPrincipal principal,
            UUID presentationId,
            UUID organizationId,
            UUID customerId,
            UUID membershipId,
            UUID locationId) {
        if (!properties.isEnabled()) {
            throw DomainFailure.of(404, "PURCHASE_DISABLED", "Manual purchase is disabled");
        }
        if (principal == null || LocalDemoFixture.isCanonical(organizationId, membershipId)) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
        jdbc.sql("""
                update loyalty.purchase_authorization
                set status = 'EXPIRED', expired_at = clock_timestamp()
                where staff_session_id = :session
                  and status = 'ACTIVE'
                  and expires_at <= clock_timestamp()
                """)
                .param("session", principal.sessionId())
                .update();
        Integer pending = jdbc.sql("""
                select count(*)
                from loyalty.purchase_authorization
                where staff_session_id = :session
                  and status = 'ACTIVE'
                """)
                .param("session", principal.sessionId())
                .query(Integer.class)
                .single();
        if (pending != null && pending > 0) {
            throw DomainFailure.of(409, "PURCHASE_PENDING", "Finish or cancel the current purchase first");
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into loyalty.purchase_authorization (
                    id, organization_id, location_id, membership_id, customer_id,
                    staff_user_id, staff_session_id, qr_presentation_id, source, status,
                    created_at, expires_at)
                values (
                    :id, :organization, :location, :membership, :customer,
                    :staff, :session, :presentation, 'STAFF_ATTESTED', 'ACTIVE',
                    now(), now() + interval '5 minutes')
                """)
                .param("id", id)
                .param("organization", organizationId)
                .param("location", locationId)
                .param("membership", membershipId)
                .param("customer", customerId)
                .param("staff", principal.staffUserId())
                .param("session", principal.sessionId())
                .param("presentation", presentationId)
                .update();
        Instant expiresAt = jdbc.sql("""
                select expires_at from loyalty.purchase_authorization where id = :id
                """)
                .param("id", id)
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class).toInstant())
                .single();
        audit(organizationId, principal.staffUserId(), "PURCHASE_AUTHORIZATION_OPENED", id, "{}");
        return new Opened(id, expiresAt);
    }

    public Current current(StaffPrincipal principal) {
        requireEnabled(principal);
        expireIdle(principal.sessionId());
        return jdbc.sql("""
                select a.id, a.status, a.location_id, a.membership_id, a.expires_at,
                       l.name as location_name, o.display_name as organization_name,
                       greatest(0, floor(extract(epoch from (a.expires_at - clock_timestamp())))) as remaining
                from loyalty.purchase_authorization a
                join organizations.location l
                  on l.organization_id = a.organization_id and l.id = a.location_id
                join organizations.organization o on o.id = a.organization_id
                where a.staff_session_id = :session
                  and a.staff_user_id = :staff
                  and a.status = 'ACTIVE'
                """)
                .param("session", principal.sessionId())
                .param("staff", principal.staffUserId())
                .query((rs, row) -> new Current(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("location_id", UUID.class),
                        rs.getString("location_name"),
                        rs.getString("organization_name"),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getLong("remaining")))
                .optional()
                .orElseThrow(() -> DomainFailure.of(404, "NOT_FOUND", "Purchase authorization was not found"));
    }

    public void cancel(StaffPrincipal principal, UUID authorizationId) {
        requireEnabled(principal);
        int updated = jdbc.sql("""
                update loyalty.purchase_authorization
                set status = 'CANCELLED', cancelled_at = clock_timestamp()
                where id = :id
                  and staff_session_id = :session
                  and staff_user_id = :staff
                  and status = 'ACTIVE'
                  and expires_at > clock_timestamp()
                """)
                .param("id", authorizationId)
                .param("session", principal.sessionId())
                .param("staff", principal.staffUserId())
                .update();
        if (updated != 1) {
            expireIfDue(principal, authorizationId);
            throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
        }
        UUID organizationId = jdbc.sql("""
                select organization_id from loyalty.purchase_authorization where id = :id
                """)
                .param("id", authorizationId)
                .query(UUID.class)
                .single();
        audit(organizationId, principal.staffUserId(), "PURCHASE_CANCELLED", authorizationId, "{}");
    }

    /**
     * Checks the live session, the saved location, the authorization binding, the organization
     * policy, and the idempotency key, then calls exactly one Loyalty Core command.
     * A correctable refusal leaves the authorization ACTIVE. A committed accrual is stored as
     * COMPLETED in this connection only after Core returns. The same key and amount replay
     * the stored result. A different amount with that key conflicts.
     */
    public Confirmed confirm(StaffPrincipal principal, UUID authorizationId, String amount, boolean confirmed, String idempotencyKey) {
        requireEnabled(principal);
        if (!confirmed) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        checkKey(idempotencyKey);
        long kopeks = ReceiptAmount.kopeks(amount);
        byte[] hash = requestHash(idempotencyKey, kopeks);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                tune(connection);
                Auth auth = lockAuth(connection, authorizationId);
                if (auth == null
                        || !auth.staffSessionId.equals(principal.sessionId())
                        || !auth.staffUserId.equals(principal.staffUserId())) {
                    throw DomainFailure.of(404, "NOT_FOUND", "Purchase authorization was not found");
                }
                if ("COMPLETED".equals(auth.status)) {
                    Confirmed stored = stored(auth, hash);
                    connection.commit();
                    return stored;
                }
                if (!"ACTIVE".equals(auth.status)) {
                    throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
                }
                if (LocalDemoFixture.isCanonical(auth.organizationId, auth.membershipId)) {
                    throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
                }
                Operation existing = findOperation(connection, auth);
                if (existing == null && !auth.expiresAt.isAfter(clock(connection))) {
                    markExpired(connection, auth.id);
                    connection.commit();
                    throw DomainFailure.of(409, "PURCHASE_EXPIRED", "Purchase authorization has expired");
                }
                lockLiveSession(connection, principal);
                if (existing == null) {
                    assertSelectedLocation(connection, principal, auth.locationId);
                    assertStillAssigned(connection, auth);
                    lockPolicyAndLimits(connection, auth, kopeks);
                } else if (existing.grossKopeks != kopeks || !"COMPLETED".equals(existing.status)) {
                    throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
                }
                Confirmed confirmedResult = existing == null
                        ? commitNew(connection, auth, kopeks, idempotencyKey, hash)
                        : finishExisting(connection, auth, existing, kopeks, idempotencyKey, hash);
                connection.commit();
                return confirmedResult;
            } catch (RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw data(ex);
        }
    }

    private Confirmed commitNew(Connection connection, Auth auth, long kopeks, String idempotencyKey, byte[] hash)
            throws SQLException {
        String program = programType(connection, auth.organizationId);
        Confirmed confirmedResult;
        try {
            confirmedResult = "STAMPS".equals(program)
                    ? fromStamps(loyalty.recordStampPurchase(new StampPurchaseCommand(
                            auth.organizationId, auth.locationId, auth.membershipId, auth.staffUserId,
                            auth.id.toString(), kopeks, STAMP_UNITS_PER_RECEIPT)))
                    : fromPoints(loyalty.recordPointsPurchase(new PointsPurchaseCommand(
                            auth.organizationId, auth.locationId, auth.membershipId, auth.staffUserId,
                            auth.id.toString(), kopeks, 0)));
        } catch (LoyaltyFailure failure) {
            throw loyalty(failure);
        }
        markCompleted(connection, auth, kopeks, idempotencyKey, hash, confirmedResult);
        return confirmedResult;
    }

    private Confirmed finishExisting(
            Connection connection, Auth auth, Operation existing, long kopeks, String idempotencyKey, byte[] hash) {
        Confirmed confirmedResult;
        try {
            confirmedResult = "STAMPS".equals(existing.programType)
                    ? fromStamps(loyalty.recordStampPurchase(new StampPurchaseCommand(
                            auth.organizationId, auth.locationId, auth.membershipId, auth.staffUserId,
                            auth.id.toString(), kopeks, STAMP_UNITS_PER_RECEIPT)))
                    : fromPoints(loyalty.recordPointsPurchase(new PointsPurchaseCommand(
                            auth.organizationId, auth.locationId, auth.membershipId, auth.staffUserId,
                            auth.id.toString(), kopeks, 0)));
        } catch (LoyaltyFailure failure) {
            throw loyalty(failure);
        }
        if (confirmedResult.grossKopeks() != kopeks) {
            throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
        }
        Confirmed replay = asReplay(confirmedResult);
        markCompleted(connection, auth, kopeks, idempotencyKey, hash, replay);
        return replay;
    }

    private void markCompleted(
            Connection connection, Auth auth, long kopeks, String idempotencyKey, byte[] hash, Confirmed result) {
        String snapshot = snapshot(result);
        try (PreparedStatement statement = connection.prepareStatement("""
                update loyalty.purchase_authorization
                set status = 'COMPLETED',
                    completed_at = clock_timestamp(),
                    operation_id = ?,
                    idempotency_key = ?,
                    request_hash = ?,
                    gross_kopeks = ?,
                    program_type = ?,
                    response_snapshot = cast(? as jsonb)
                where id = ?
                  and status = 'ACTIVE'
                """)) {
            statement.setObject(1, result.operationId());
            statement.setString(2, idempotencyKey);
            statement.setBytes(3, hash);
            statement.setLong(4, kopeks);
            statement.setString(5, result.programType());
            statement.setString(6, snapshot);
            statement.setObject(7, auth.id);
            if (statement.executeUpdate() != 1) {
                throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
            }
        } catch (SQLException ex) {
            throw data(ex);
        }
        audit(connection, auth.organizationId, auth.staffUserId, "PURCHASE_COMPLETED", auth.id,
                "{\"operationId\":\"" + result.operationId() + "\",\"programType\":\"" + result.programType() + "\"}");
    }

    private static Confirmed fromPoints(PointsPurchaseResult result) {
        return new Confirmed(
                result.operationId(), "POINTS", result.grossKopeks(), result.pointsEarned(), null,
                result.balance(), false);
    }

    private static Confirmed fromStamps(StampPurchaseResult result) {
        return new Confirmed(
                result.operationId(), "STAMPS", result.grossKopeks(), null, result.stampsEarned(),
                result.balance(), false);
    }

    private Confirmed stored(Auth auth, byte[] hash) {
        if (!MessageDigest.isEqual(hash, auth.requestHash) || auth.balance == null) {
            throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
        }
        return new Confirmed(
                auth.operationId, auth.programType, auth.grossKopeks, auth.pointsEarned, auth.stampsEarned,
                auth.balance, true);
    }

    private static Confirmed asReplay(Confirmed result) {
        return new Confirmed(
                result.operationId(), result.programType(), result.grossKopeks(), result.pointsEarned(),
                result.stampsEarned(), result.balance(), true);
    }

    private void lockPolicyAndLimits(Connection connection, Auth auth, long kopeks) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select currency_code, max_check_kopeks, max_staff_daily_kopeks, max_membership_daily_kopeks
                from loyalty.manual_purchase_policy
                where organization_id = ?
                for update
                """)) {
            statement.setObject(1, auth.organizationId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw DomainFailure.of(403, "POLICY_REQUIRED", "Manual purchase policy is not configured");
                }
                if (!"RUB".equals(rows.getString("currency_code")) || kopeks > rows.getLong("max_check_kopeks")) {
                    throw DomainFailure.of(409, "LIMIT_EXCEEDED", "Manual purchase limit exceeded");
                }
                long staffCap = rows.getLong("max_staff_daily_kopeks");
                long memberCap = rows.getLong("max_membership_daily_kopeks");
                if (kopeks > staffCap || kopeks > memberCap) {
                    throw DomainFailure.of(409, "LIMIT_EXCEEDED", "Manual purchase limit exceeded");
                }
                if (spentToday(connection, auth, true) + kopeks > staffCap
                        || spentToday(connection, auth, false) + kopeks > memberCap
                        || tooSoon(connection, auth, true)
                        || tooSoon(connection, auth, false)) {
                    throw DomainFailure.of(409, "LIMIT_EXCEEDED", "Manual purchase limit exceeded");
                }
            }
        }
    }

    private static long spentToday(Connection connection, Auth auth, boolean staff) throws SQLException {
        String column = staff ? "a.staff_user_id" : "a.membership_id";
        UUID value = staff ? auth.staffUserId : auth.membershipId;
        try (PreparedStatement statement = connection.prepareStatement("""
                select coalesce(sum(a.gross_kopeks), 0)
                from loyalty.purchase_authorization a
                join organizations.organization o on o.id = a.organization_id
                where a.organization_id = ?
                  and %s = ?
                  and a.status = 'COMPLETED'
                  and a.completed_at >= (date_trunc('day', clock_timestamp() at time zone o.timezone_id)
                      at time zone o.timezone_id)
                  and a.completed_at < ((date_trunc('day', clock_timestamp() at time zone o.timezone_id)
                      + interval '1 day') at time zone o.timezone_id)
                """.formatted(column))) {
            statement.setObject(1, auth.organizationId);
            statement.setObject(2, value);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static boolean tooSoon(Connection connection, Auth auth, boolean staff) throws SQLException {
        String column = staff ? "staff_user_id" : "membership_id";
        UUID value = staff ? auth.staffUserId : auth.membershipId;
        try (PreparedStatement statement = connection.prepareStatement("""
                select exists (
                    select 1
                    from loyalty.purchase_authorization a
                    join loyalty.manual_purchase_policy p on p.organization_id = a.organization_id
                    where a.organization_id = ?
                      and a.%s = ?
                      and a.status = 'COMPLETED'
                      and a.completed_at > clock_timestamp() - p.min_interval
                )
                """.formatted(column))) {
            statement.setObject(1, auth.organizationId);
            statement.setObject(2, value);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static void assertStillAssigned(Connection connection, Auth auth) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select
                    (select approval_status = 'APPROVED' from organizations.organization where id = ?) as org_ok,
                    (select lifecycle_status = 'ACTIVE'
                     from organizations.location
                     where organization_id = ? and id = ?) as location_ok,
                    (select state = 'ACTIVE'
                     from customers.membership
                     where organization_id = ? and id = ? and customer_id = ?) as member_ok,
                    (select status = 'ACTIVE'
                     from organizations.staff_role
                     where organization_id = ? and staff_user_id = ? and role = 'BARISTA') as role_ok,
                    (select status = 'ACTIVE'
                     from organizations.location_assignment
                     where organization_id = ? and staff_user_id = ? and location_id = ? and role = 'BARISTA') as assignment_ok
                """)) {
            statement.setObject(1, auth.organizationId);
            statement.setObject(2, auth.organizationId);
            statement.setObject(3, auth.locationId);
            statement.setObject(4, auth.organizationId);
            statement.setObject(5, auth.membershipId);
            statement.setObject(6, auth.customerId);
            statement.setObject(7, auth.organizationId);
            statement.setObject(8, auth.staffUserId);
            statement.setObject(9, auth.organizationId);
            statement.setObject(10, auth.staffUserId);
            statement.setObject(11, auth.locationId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                if (!rows.getBoolean("org_ok") || !rows.getBoolean("location_ok") || !rows.getBoolean("member_ok")
                        || !rows.getBoolean("role_ok") || !rows.getBoolean("assignment_ok")) {
                    throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
                }
            }
        }
    }

    private static void assertSelectedLocation(Connection connection, StaffPrincipal principal, UUID locationId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select selected_location_id
                from identity.staff_browser_session
                where staff_session_id = ? and staff_user_id = ?
                for update
                """)) {
            statement.setObject(1, principal.sessionId());
            statement.setObject(2, principal.staffUserId());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || locationId == null || !locationId.equals(rows.getObject(1, UUID.class))) {
                    throw DomainFailure.of(409, "LOCATION_MISMATCH", "Selected location does not match the purchase");
                }
            }
        }
    }

    private static void lockLiveSession(Connection connection, StaffPrincipal principal) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select id
                from identity.staff_session
                where id = ?
                  and staff_user_id = ?
                  and revoked_at is null
                  and expires_at > clock_timestamp()
                for update
                """)) {
            statement.setObject(1, principal.sessionId());
            statement.setObject(2, principal.staffUserId());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
                }
            }
        }
    }

    private static String programType(Connection connection, UUID organizationId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select program_type
                from loyalty.program_version
                where organization_id = ?
                order by version_number desc, id desc
                limit 1
                """)) {
            statement.setObject(1, organizationId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw DomainFailure.of(409, "PROGRAM_NOT_CONFIGURED", "Loyalty program is not configured");
                }
                String type = rows.getString(1);
                if (!"POINTS".equals(type) && !"STAMPS".equals(type)) {
                    throw DomainFailure.of(409, "PROGRAM_NOT_CONFIGURED", "Loyalty program is not configured");
                }
                return type;
            }
        }
    }

    private static Operation findOperation(Connection connection, Auth auth) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select status, gross_kopeks, idempotency_scope
                from loyalty.operation
                where organization_id = ?
                  and idempotency_key = ?
                  and idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                """)) {
            statement.setObject(1, auth.organizationId);
            statement.setString(2, auth.id.toString());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                String scope = rows.getString("idempotency_scope");
                return new Operation(
                        rows.getString("status"),
                        rows.getLong("gross_kopeks"),
                        "PURCHASE_STAMPS".equals(scope) ? "STAMPS" : "POINTS");
            }
        }
    }

    private static Auth lockAuth(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select id, organization_id, location_id, membership_id, customer_id, staff_user_id,
                       staff_session_id, status, expires_at, operation_id, request_hash, gross_kopeks,
                       program_type, response_snapshot::text as snapshot
                from loyalty.purchase_authorization
                where id = ?
                for update
                """)) {
            statement.setObject(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                String snapshot = rows.getString("snapshot");
                return new Auth(
                        rows.getObject("id", UUID.class),
                        rows.getObject("organization_id", UUID.class),
                        rows.getObject("location_id", UUID.class),
                        rows.getObject("membership_id", UUID.class),
                        rows.getObject("customer_id", UUID.class),
                        rows.getObject("staff_user_id", UUID.class),
                        rows.getObject("staff_session_id", UUID.class),
                        rows.getString("status"),
                        rows.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rows.getObject("operation_id", UUID.class),
                        rows.getBytes("request_hash"),
                        rows.getObject("gross_kopeks") == null ? 0 : rows.getLong("gross_kopeks"),
                        rows.getString("program_type"),
                        longField(snapshot, "pointsEarned"),
                        intField(snapshot, "stampsEarned"),
                        longField(snapshot, "balance"));
            }
        }
    }

    private static Instant clock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("select clock_timestamp()");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getObject(1, OffsetDateTime.class).toInstant();
        }
    }

    private static void markExpired(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                update loyalty.purchase_authorization
                set status = 'EXPIRED', expired_at = clock_timestamp()
                where id = ? and status = 'ACTIVE'
                """)) {
            statement.setObject(1, id);
            statement.executeUpdate();
        }
    }

    private static void tune(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "select set_config('lock_timeout', '2000ms', true), set_config('statement_timeout', '10000ms', true)")) {
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
            }
        }
    }

    private void expireIdle(UUID sessionId) {
        jdbc.sql("""
                update loyalty.purchase_authorization
                set status = 'EXPIRED', expired_at = clock_timestamp()
                where staff_session_id = :session
                  and status = 'ACTIVE'
                  and expires_at <= clock_timestamp()
                """)
                .param("session", sessionId)
                .update();
    }

    private void expireIfDue(StaffPrincipal principal, UUID authorizationId) {
        jdbc.sql("""
                update loyalty.purchase_authorization
                set status = 'EXPIRED', expired_at = clock_timestamp()
                where id = :id
                  and staff_session_id = :session
                  and staff_user_id = :staff
                  and status = 'ACTIVE'
                  and expires_at <= clock_timestamp()
                """)
                .param("id", authorizationId)
                .param("session", principal.sessionId())
                .param("staff", principal.staffUserId())
                .update();
    }

    private void requireEnabled(StaffPrincipal principal) {
        if (!properties.isEnabled()) {
            throw DomainFailure.of(404, "PURCHASE_DISABLED", "Manual purchase is disabled");
        }
        if (principal == null) {
            throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
        }
    }

    private static void checkKey(String key) {
        if (key == null || key.length() < 1 || key.length() > 128) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            }
        }
    }

    private static byte[] requestHash(String key, long kopeks) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((key + "\n" + kopeks).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static String snapshot(Confirmed result) {
        return "{\"operationId\":\"" + result.operationId()
                + "\",\"programType\":\"" + result.programType()
                + "\",\"grossKopeks\":" + result.grossKopeks()
                + ",\"pointsEarned\":" + json(result.pointsEarned())
                + ",\"stampsEarned\":" + json(result.stampsEarned())
                + ",\"balance\":" + result.balance() + "}";
    }

    private static String json(Number value) {
        return value == null ? "null" : value.toString();
    }

    private static Long longField(String snapshot, String name) {
        if (snapshot == null || !snapshot.contains("\"" + name + "\":")) {
            return null;
        }
        String tail = snapshot.substring(snapshot.indexOf("\"" + name + "\":") + name.length() + 3);
        int end = tail.indexOf(',');
        if (end < 0) {
            end = tail.indexOf('}');
        }
        String value = tail.substring(0, end).trim();
        return "null".equals(value) ? null : Long.valueOf(value);
    }

    private static Integer intField(String snapshot, String name) {
        Long value = longField(snapshot, name);
        return value == null ? null : value.intValue();
    }

    private void audit(UUID organizationId, UUID actor, String action, UUID target, String metadata) {
        jdbc.sql("""
                insert into infrastructure.audit_event
                    (organization_id, actor_user_id, action, target_type, target_id, correlation_id, metadata)
                values
                    (:organization, :actor, :action, 'PURCHASE_AUTHORIZATION', :target, :correlation, cast(:metadata as jsonb))
                """)
                .param("organization", organizationId)
                .param("actor", actor)
                .param("action", action)
                .param("target", target)
                .param("correlation", target)
                .param("metadata", metadata)
                .update();
    }

    private static void audit(
            Connection connection, UUID organizationId, UUID actor, String action, UUID target, String metadata) {
        try (PreparedStatement statement = connection.prepareStatement("""
                insert into infrastructure.audit_event
                    (organization_id, actor_user_id, action, target_type, target_id, correlation_id, metadata)
                values (?, ?, ?, 'PURCHASE_AUTHORIZATION', ?, ?, cast(? as jsonb))
                """)) {
            statement.setObject(1, organizationId);
            statement.setObject(2, actor);
            statement.setString(3, action);
            statement.setObject(4, target);
            statement.setObject(5, target);
            statement.setString(6, metadata);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw data(ex);
        }
    }

    private static DomainFailure loyalty(LoyaltyFailure failure) {
        return switch (failure.code()) {
            case IDEMPOTENCY_KEY_REUSED -> DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
            case INVALID_COMMAND, INVALID_IDEMPOTENCY_KEY ->
                    DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
            default -> DomainFailure.of(409, failure.code().name(), "Purchase was not committed");
        };
    }

    private static DomainFailure data(SQLException ex) {
        if ("55P03".equals(ex.getSQLState()) || (ex.getSQLState() != null && ex.getSQLState().startsWith("40"))) {
            return DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
        }
        return DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Dependency unavailable");
    }

    public record Current(
            UUID authorizationId,
            String status,
            UUID locationId,
            String locationName,
            String organizationName,
            UUID membershipId,
            Instant expiresAt,
            long remainingSeconds) {
    }

    public record Confirmed(
            UUID operationId,
            String programType,
            long grossKopeks,
            Long pointsEarned,
            Integer stampsEarned,
            long balance,
            boolean replayed) {
    }

    private record Auth(
            UUID id,
            UUID organizationId,
            UUID locationId,
            UUID membershipId,
            UUID customerId,
            UUID staffUserId,
            UUID staffSessionId,
            String status,
            Instant expiresAt,
            UUID operationId,
            byte[] requestHash,
            long grossKopeks,
            String programType,
            Long pointsEarned,
            Integer stampsEarned,
            Long balance) {
    }

    private record Operation(String status, long grossKopeks, String programType) {
    }
}
