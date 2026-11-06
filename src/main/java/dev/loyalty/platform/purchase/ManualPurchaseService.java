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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
 * Loyalty Core refuses an ambient transaction and commits its own. The accepted amount
 * and the client idempotency key are stored on the authorization before that call, while
 * this service holds {@code manual_purchase_policy} {@code FOR UPDATE}. Core then takes
 * its own share locks. This connection does not hold {@code staff_session} across the
 * Core call, so it does not invert the password-reset order (organization, then staff user).
 *
 * <p>A committed {@code loyalty.operation} whose idempotency key is the authorization id
 * is the financial truth for quotas, frequency, cancel, and expiry. {@code COMPLETED} on
 * the authorization is the recovered link to that operation, not the proof that the
 * accrual happened. Pending operations count until their outcome is known.
 *
 * <p>A stamp receipt always submits {@code paidCoffeeUnits = 1}. The barista types the
 * money amount, never the number of stamps. The core applies the program threshold.
 * Points redemption is not part of this flow.
 */
@Service
public class ManualPurchaseService implements PurchaseScanOpener {

    static final int STAMP_UNITS_PER_RECEIPT = 1;

    /**
     * Test seam. The next new Core commit skips authorization finalization and leaves
     * the committed operation in place. Production callers never set this.
     */
    private static final AtomicBoolean FAIL_NEXT_FINALIZATION = new AtomicBoolean();
    private static final AtomicReference<Runnable> AFTER_BINDING = new AtomicReference<>();
    private static final AtomicReference<Runnable> BEFORE_CORE = new AtomicReference<>();

    public static void failNextFinalization() {
        FAIL_NEXT_FINALIZATION.set(true);
    }

    public static void clearFinalizationFault() {
        FAIL_NEXT_FINALIZATION.set(false);
    }

    /** Test hook. Runs after the amount binding is committed and before it is locked again. */
    public static void runAfterNextBinding(Runnable action) {
        AFTER_BINDING.set(action);
    }

    /** Test hook. Runs while the authorization row lock is held and before Core. */
    public static void runBeforeNextCore(Runnable action) {
        BEFORE_CORE.set(action);
    }

    public static void clearRaceHooks() {
        AFTER_BINDING.set(null);
        BEFORE_CORE.set(null);
    }

    private static void fire(AtomicReference<Runnable> hook) {
        Runnable action = hook.getAndSet(null);
        if (action != null) {
            action.run();
        }
    }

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
        reconcileSession(principal.sessionId());
        jdbc.sql("""
                update loyalty.purchase_authorization a
                set status = 'EXPIRED', expired_at = clock_timestamp(),
                    idempotency_key = null, request_hash = null, gross_kopeks = null
                where a.staff_session_id = :session
                  and a.status = 'ACTIVE'
                  and a.expires_at <= clock_timestamp()
                  and not exists (
                      select 1 from loyalty.operation o
                      where o.organization_id = a.organization_id
                        and o.idempotency_key = a.id::text
                        and o.kind = 'PURCHASE'
                        and o.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and o.status in ('COMPLETED', 'PENDING')
                  )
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
        reconcileSession(principal.sessionId());
        expireIdle(principal.sessionId());
        Current active = loadCurrent(principal, "ACTIVE");
        if (active != null) {
            return active;
        }
        Current recovered = loadCurrent(principal, "COMPLETED");
        if (recovered != null) {
            return recovered;
        }
        throw DomainFailure.of(404, "NOT_FOUND", "Purchase authorization was not found");
    }

    /**
     * @return the committed purchase when cancel would hide it, otherwise {@code null}
     *         after a real cancellation
     */
    public Confirmed cancel(StaffPrincipal principal, UUID authorizationId) {
        requireEnabled(principal);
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
                if (LocalDemoFixture.isCanonical(auth.organizationId, auth.membershipId)) {
                    throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
                }
                Operation existing = findOperation(connection, auth);
                if (existing != null && "COMPLETED".equals(existing.status)) {
                    Confirmed result = fromOperation(existing);
                    if (auth.clientKey != null && auth.requestHash != null && existing.grossKopeks == auth.grossKopeks) {
                        result = markCompleted(connection, auth, existing.grossKopeks, auth.clientKey, auth.requestHash, result);
                    }
                    connection.commit();
                    return result;
                }
                if (existing != null) {
                    throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                }
                if (!"ACTIVE".equals(auth.status)) {
                    throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
                }
                if (!auth.expiresAt.isAfter(clock(connection))) {
                    if (!markExpired(connection, auth.id)) {
                        throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                    }
                    connection.commit();
                    throw DomainFailure.of(409, "PURCHASE_EXPIRED", "Purchase authorization has expired");
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        update loyalty.purchase_authorization
                        set status = 'CANCELLED', cancelled_at = clock_timestamp(),
                            idempotency_key = null, request_hash = null, gross_kopeks = null
                        where id = ?
                          and status = 'ACTIVE'
                        """)) {
                    statement.setObject(1, authorizationId);
                    if (statement.executeUpdate() != 1) {
                        throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
                    }
                }
                audit(connection, auth.organizationId, auth.staffUserId, "PURCHASE_CANCELLED", auth.id, "{}");
                connection.commit();
                return null;
            } catch (RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw data(ex);
        }
    }

    /**
     * Checks the live session, the saved location, the authorization binding, the organization
     * policy, and the idempotency key, then calls exactly one Loyalty Core command.
     * The accepted amount is committed on the authorization before Core runs. Quotas count
     * committed and pending Core operations even when this row is not {@code COMPLETED} yet.
     * The same key and amount restore the original operation. A different amount conflicts.
     */
    public Confirmed confirm(StaffPrincipal principal, UUID authorizationId, String amount, boolean confirmed, String idempotencyKey) {
        requireEnabled(principal);
        if (!confirmed) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        checkKey(idempotencyKey);
        long kopeks = ReceiptAmount.kopeks(amount);
        byte[] hash = requestHash(idempotencyKey, kopeks);
        reconcileAuthorization(authorizationId);
        try (Connection gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            try {
                tune(gate);
                Auth held = requireAuth(gate, principal, authorizationId);
                Operation known = findOperation(gate, held);
                if (known != null && "COMPLETED".equals(known.status)) {
                    Confirmed restored = restore(gate, held, known, idempotencyKey, hash, kopeks);
                    gate.commit();
                    return restored;
                }
                if (known != null) {
                    throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                }
                if (!"ACTIVE".equals(held.status)) {
                    throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
                }
                if (!held.expiresAt.isAfter(clock(gate))) {
                    if (!markExpired(gate, held.id)) {
                        throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                    }
                    gate.commit();
                    throw DomainFailure.of(409, "PURCHASE_EXPIRED", "Purchase authorization has expired");
                }
                gate.rollback();
                gate.setAutoCommit(false);
                tune(gate);
                if (!lockPolicy(gate, held.organizationId)) {
                    throw DomainFailure.of(403, "POLICY_REQUIRED", "Manual purchase policy is not configured");
                }
                try (Connection bind = dataSource.getConnection()) {
                    bind.setAutoCommit(false);
                    try {
                        tune(bind);
                        Auth auth = requireAuth(bind, principal, authorizationId);
                        Operation existing = findOperation(bind, auth);
                        if (existing != null && "COMPLETED".equals(existing.status)) {
                            Confirmed restored = restore(bind, auth, existing, idempotencyKey, hash, kopeks);
                            bind.commit();
                            gate.commit();
                            return restored;
                        }
                        if (existing != null) {
                            throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                        }
                        if (!"ACTIVE".equals(auth.status)) {
                            throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
                        }
                        if (!auth.expiresAt.isAfter(clock(bind))) {
                            if (!markExpired(bind, auth.id)) {
                                throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
                            }
                            bind.commit();
                            gate.commit();
                            throw DomainFailure.of(409, "PURCHASE_EXPIRED", "Purchase authorization has expired");
                        }
                        lockLiveSession(bind, principal);
                        assertSelectedLocation(bind, principal, auth.locationId);
                        assertStillAssigned(bind, auth);
                        enforceLimits(gate, auth, kopeks);
                        rememberPayload(bind, auth, idempotencyKey, hash, kopeks);
                        bind.commit();
                    } catch (RuntimeException ex) {
                        bind.rollback();
                        throw ex;
                    }
                }
                fire(AFTER_BINDING);
                Auth auth = requireAuth(gate, principal, authorizationId);
                if (!readyForCore(gate, principal, auth, idempotencyKey, hash, kopeks)) {
                    Operation existing = findOperation(gate, auth);
                    Confirmed restored = restore(gate, auth, existing, idempotencyKey, hash, kopeks);
                    gate.commit();
                    return restored;
                }
                fire(BEFORE_CORE);
                Confirmed created = commitNew(gate, auth, kopeks, idempotencyKey, hash);
                gate.commit();
                return created;
            } catch (RuntimeException ex) {
                gate.rollback();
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
        if (FAIL_NEXT_FINALIZATION.compareAndSet(true, false)) {
            throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Dependency unavailable");
        }
        return markCompleted(connection, auth, kopeks, idempotencyKey, hash, confirmedResult);
    }

    /**
     * @return {@code true} when this locked authorization may call Core
     */
    private boolean readyForCore(
            Connection connection, StaffPrincipal principal, Auth auth, String idempotencyKey, byte[] hash, long kopeks)
            throws SQLException {
        Operation existing = findOperation(connection, auth);
        if (existing != null && "COMPLETED".equals(existing.status)) {
            return false;
        }
        if (existing != null) {
            throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
        }
        if (!"ACTIVE".equals(auth.status)) {
            throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
        }
        if (!auth.expiresAt.isAfter(clock(connection))) {
            if (!markExpired(connection, auth.id)) {
                throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
            }
            connection.commit();
            throw DomainFailure.of(409, "PURCHASE_EXPIRED", "Purchase authorization has expired");
        }
        boolean bindingPresent = auth.clientKey != null && auth.requestHash != null && auth.grossKopeks > 0;
        boolean bindingMatches = bindingPresent
                && auth.clientKey.equals(idempotencyKey)
                && MessageDigest.isEqual(auth.requestHash, hash)
                && auth.grossKopeks == kopeks;
        if (!bindingMatches) {
            if (bindingPresent) {
                throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
            }
            throw DomainFailure.of(409, "PURCHASE_CLOSED", "Purchase authorization is closed");
        }
        readLiveSession(connection, principal);
        readSelectedLocation(connection, principal, auth.locationId);
        assertStillAssigned(connection, auth);
        return true;
    }

    private void releaseAbandonedReservations() {
        java.util.List<UUID> ids = jdbc.sql("""
                select a.id
                from loyalty.purchase_authorization a
                where a.status = 'ACTIVE'
                  and a.gross_kopeks is not null
                  and a.expires_at <= clock_timestamp()
                  and not exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status in ('COMPLETED', 'PENDING')
                  )
                """)
                .query(UUID.class)
                .list();
        for (UUID id : ids) {
            settleReservation(id);
        }
    }

    private void releaseAbandonedOn(Connection connection, UUID organizationId, UUID exceptId) throws SQLException {
        java.util.List<UUID> ids = new java.util.ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                select a.id
                from loyalty.purchase_authorization a
                where a.organization_id = ?
                  and a.id <> ?
                  and a.status = 'ACTIVE'
                  and a.gross_kopeks is not null
                  and a.expires_at <= clock_timestamp()
                  and not exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status in ('COMPLETED', 'PENDING')
                  )
                """)) {
            statement.setObject(1, organizationId);
            statement.setObject(2, exceptId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getObject(1, UUID.class));
                }
            }
        }
        for (UUID id : ids) {
            settleReservation(connection, id);
        }
    }

    private void settleReservation(Connection connection, UUID authorizationId) throws SQLException {
        Auth auth = lockAuth(connection, authorizationId);
        if (auth == null || !"ACTIVE".equals(auth.status)) {
            return;
        }
        Operation existing = findOperation(connection, auth);
        if (existing != null && "COMPLETED".equals(existing.status)) {
            if (auth.clientKey != null && auth.requestHash != null && existing.grossKopeks == auth.grossKopeks) {
                markCompleted(connection, auth, existing.grossKopeks, auth.clientKey, auth.requestHash, fromOperation(existing));
            }
            return;
        }
        if (existing != null || auth.expiresAt.isAfter(clock(connection))) {
            return;
        }
        markExpired(connection, auth.id);
    }

    /**
     * Links every committed purchase operation back to its authorization.
     * Startup and the purchase routes call this so a crashed finalization does not
     * wait for the original browser.
     */
    public int reconcileOutstanding() {
        java.util.List<UUID> ids = jdbc.sql("""
                select a.id
                from loyalty.purchase_authorization a
                join loyalty.operation op
                  on op.organization_id = a.organization_id
                 and op.idempotency_key = a.id::text
                 and op.kind = 'PURCHASE'
                 and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                 and op.status = 'COMPLETED'
                where a.status <> 'COMPLETED'
                  and a.idempotency_key is not null
                  and a.request_hash is not null
                """)
                .query(UUID.class)
                .list();
        int repaired = 0;
        for (UUID id : ids) {
            if (reconcileAuthorization(id)) {
                repaired++;
            }
        }
        releaseAbandonedReservations();
        return repaired;
    }

    /**
     * Closes an expired amount binding when no Core operation exists.
     * A row lock waits out an in-flight confirm before the decision.
     */
    public void settleReservation(UUID authorizationId) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                tune(connection);
                settleReservation(connection, authorizationId);
                connection.commit();
            } catch (RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw data(ex);
        }
    }

    private void reconcileSession(UUID sessionId) {
        java.util.List<UUID> ids = jdbc.sql("""
                select a.id
                from loyalty.purchase_authorization a
                where a.staff_session_id = :session
                  and a.status <> 'COMPLETED'
                  and exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status = 'COMPLETED'
                  )
                """)
                .param("session", sessionId)
                .query(UUID.class)
                .list();
        for (UUID id : ids) {
            reconcileAuthorization(id);
        }
    }

    private boolean reconcileAuthorization(UUID authorizationId) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                tune(connection);
                Auth auth = lockAuth(connection, authorizationId);
                if (auth == null || "COMPLETED".equals(auth.status)
                        || auth.clientKey == null || auth.requestHash == null) {
                    connection.commit();
                    return false;
                }
                Operation existing = findOperation(connection, auth);
                if (existing == null || !"COMPLETED".equals(existing.status)
                        || existing.grossKopeks != auth.grossKopeks) {
                    connection.commit();
                    return false;
                }
                markCompleted(connection, auth, existing.grossKopeks, auth.clientKey, auth.requestHash,
                        fromOperation(existing));
                connection.commit();
                return true;
            } catch (RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw data(ex);
        }
    }

    private Current loadCurrent(StaffPrincipal principal, String status) {
        String window = "COMPLETED".equals(status)
                ? " and a.completed_at > clock_timestamp() - interval '10 minutes'"
                : "";
        return jdbc.sql("""
                select a.id, a.status, a.location_id, a.membership_id, a.expires_at,
                       a.operation_id, a.program_type, a.gross_kopeks,
                       a.response_snapshot::text as snapshot,
                       l.name as location_name, o.display_name as organization_name,
                       greatest(0, floor(extract(epoch from (a.expires_at - clock_timestamp())))) as remaining
                from loyalty.purchase_authorization a
                join organizations.location l
                  on l.organization_id = a.organization_id and l.id = a.location_id
                join organizations.organization o on o.id = a.organization_id
                where a.staff_session_id = :session
                  and a.staff_user_id = :staff
                  and a.status = :status
                """ + window + """
                order by a.completed_at desc nulls last, a.created_at desc
                limit 1
                """)
                .param("session", principal.sessionId())
                .param("staff", principal.staffUserId())
                .param("status", status)
                .query((rs, row) -> {
                    String snapshot = rs.getString("snapshot");
                    boolean completed = "COMPLETED".equals(rs.getString("status"));
                    return new Current(
                            rs.getObject("id", UUID.class),
                            rs.getString("status"),
                            rs.getObject("location_id", UUID.class),
                            rs.getString("location_name"),
                            rs.getString("organization_name"),
                            rs.getObject("membership_id", UUID.class),
                            rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                            rs.getLong("remaining"),
                            rs.getObject("operation_id", UUID.class),
                            rs.getString("program_type"),
                            rs.getObject("gross_kopeks") == null ? null : rs.getLong("gross_kopeks"),
                            completed ? longField(snapshot, "pointsEarned") : null,
                            completed ? intField(snapshot, "stampsEarned") : null,
                            completed ? longField(snapshot, "balance") : null,
                            completed ? Boolean.TRUE : null);
                })
                .optional()
                .orElse(null);
    }

    private static Auth requireAuth(Connection connection, StaffPrincipal principal, UUID id) throws SQLException {
        Auth auth = lockAuth(connection, id);
        if (auth == null
                || !auth.staffSessionId.equals(principal.sessionId())
                || !auth.staffUserId.equals(principal.staffUserId())) {
            throw DomainFailure.of(404, "NOT_FOUND", "Purchase authorization was not found");
        }
        if (LocalDemoFixture.isCanonical(auth.organizationId, auth.membershipId)) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
        return auth;
    }

    private static void rememberPayload(Connection connection, Auth auth, String key, byte[] hash, long kopeks)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                update loyalty.purchase_authorization
                set idempotency_key = ?, request_hash = ?, gross_kopeks = ?
                where id = ?
                  and status = 'ACTIVE'
                  and (
                      (idempotency_key is null and request_hash is null and gross_kopeks is null)
                      or (idempotency_key = ? and request_hash = ? and gross_kopeks = ?)
                  )
                """)) {
            statement.setString(1, key);
            statement.setBytes(2, hash);
            statement.setLong(3, kopeks);
            statement.setObject(4, auth.id);
            statement.setString(5, key);
            statement.setBytes(6, hash);
            statement.setLong(7, kopeks);
            if (statement.executeUpdate() != 1) {
                throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
            }
        }
    }

    private Confirmed restore(
            Connection connection, Auth auth, Operation existing, String key, byte[] hash, long kopeks) {
        if (existing.grossKopeks != kopeks
                || (auth.requestHash != null && !MessageDigest.isEqual(auth.requestHash, hash))) {
            throw DomainFailure.of(409, "IDEMPOTENCY_CONFLICT", "Idempotency key was reused");
        }
        String storedKey = auth.clientKey == null ? key : auth.clientKey;
        byte[] storedHash = auth.requestHash == null ? hash : auth.requestHash;
        return markCompleted(connection, auth, kopeks, storedKey, storedHash, fromOperation(existing));
    }

    private static Confirmed fromOperation(Operation existing) {
        Long balance = longField(existing.snapshot, "balance");
        if (balance == null) {
            throw DomainFailure.of(409, "PURCHASE_BUSY", "Purchase is busy");
        }
        return new Confirmed(
                existing.id, existing.programType, existing.grossKopeks,
                longField(existing.snapshot, "pointsEarned"),
                intField(existing.snapshot, "stampsEarned"),
                balance, true);
    }

    private Confirmed markCompleted(
            Connection connection, Auth auth, long kopeks, String idempotencyKey, byte[] hash, Confirmed result) {
        if ("COMPLETED".equals(auth.status)) {
            return stored(auth, hash);
        }
        String snapshot = snapshot(result);
        try (PreparedStatement statement = connection.prepareStatement("""
                update loyalty.purchase_authorization
                set status = 'COMPLETED',
                    completed_at = coalesce(completed_at, clock_timestamp()),
                    cancelled_at = null,
                    expired_at = null,
                    operation_id = ?,
                    idempotency_key = ?,
                    request_hash = ?,
                    gross_kopeks = ?,
                    program_type = ?,
                    response_snapshot = cast(? as jsonb)
                where id = ?
                  and status <> 'COMPLETED'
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
        return result;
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

    private static boolean lockPolicy(Connection connection, UUID organizationId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select organization_id
                from loyalty.manual_purchase_policy
                where organization_id = ?
                for update
                """)) {
            statement.setObject(1, organizationId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void enforceLimits(Connection connection, Auth auth, long kopeks) throws SQLException {
        releaseAbandonedOn(connection, auth.organizationId, auth.id);
        try (PreparedStatement statement = connection.prepareStatement("""
                select currency_code, max_check_kopeks, max_staff_daily_kopeks, max_membership_daily_kopeks
                from loyalty.manual_purchase_policy
                where organization_id = ?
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
                if (kopeks > staffCap || kopeks > memberCap
                        || spentToday(connection, auth, true) + kopeks > staffCap
                        || spentToday(connection, auth, false) + kopeks > memberCap
                        || tooSoon(connection, auth, true)
                        || tooSoon(connection, auth, false)) {
                    throw DomainFailure.of(409, "LIMIT_EXCEEDED", "Manual purchase limit exceeded");
                }
            }
        }
    }

    private static long spentToday(Connection connection, Auth auth, boolean staff) throws SQLException {
        String actor = staff ? "op.actor_user_id" : "op.membership_id";
        String reserved = staff ? "a.staff_user_id" : "a.membership_id";
        UUID value = staff ? auth.staffUserId : auth.membershipId;
        try (PreparedStatement statement = connection.prepareStatement("""
                select coalesce(sum(amount), 0) from (
                    select op.gross_kopeks as amount
                    from loyalty.operation op
                    join organizations.organization o on o.id = op.organization_id
                    where op.organization_id = ?
                      and %s = ?
                      and op.kind = 'PURCHASE'
                      and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                      and op.status in ('COMPLETED', 'PENDING')
                      and coalesce(op.committed_at, op.created_at) >= (
                          date_trunc('day', clock_timestamp() at time zone o.timezone_id) at time zone o.timezone_id)
                      and coalesce(op.committed_at, op.created_at) < (
                          (date_trunc('day', clock_timestamp() at time zone o.timezone_id) + interval '1 day')
                          at time zone o.timezone_id)
                    union all
                    select a.gross_kopeks
                    from loyalty.purchase_authorization a
                    where a.organization_id = ?
                      and %s = ?
                      and a.id <> ?
                      and a.status = 'ACTIVE'
                      and a.expires_at > clock_timestamp()
                      and a.gross_kopeks is not null
                      and not exists (
                          select 1 from loyalty.operation op
                          where op.organization_id = a.organization_id
                            and op.idempotency_key = a.id::text
                            and op.kind = 'PURCHASE'
                            and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                            and op.status in ('COMPLETED', 'PENDING')
                      )
                ) accounted
                """.formatted(actor, reserved))) {
            statement.setObject(1, auth.organizationId);
            statement.setObject(2, value);
            statement.setObject(3, auth.organizationId);
            statement.setObject(4, value);
            statement.setObject(5, auth.id);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static boolean tooSoon(Connection connection, Auth auth, boolean staff) throws SQLException {
        String actor = staff ? "op.actor_user_id" : "op.membership_id";
        UUID value = staff ? auth.staffUserId : auth.membershipId;
        try (PreparedStatement statement = connection.prepareStatement("""
                select exists (
                    select 1
                    from loyalty.operation op
                    join loyalty.manual_purchase_policy p on p.organization_id = op.organization_id
                    where op.organization_id = ?
                      and %s = ?
                      and op.kind = 'PURCHASE'
                      and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                      and op.status in ('COMPLETED', 'PENDING')
                      and coalesce(op.committed_at, op.created_at) > clock_timestamp() - p.min_interval
                )
                """.formatted(actor))) {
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

    private static void readLiveSession(Connection connection, StaffPrincipal principal) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select id
                from identity.staff_session
                where id = ?
                  and staff_user_id = ?
                  and revoked_at is null
                  and expires_at > clock_timestamp()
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

    private static void readSelectedLocation(Connection connection, StaffPrincipal principal, UUID locationId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select selected_location_id
                from identity.staff_browser_session
                where staff_session_id = ? and staff_user_id = ?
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
                select id, status, gross_kopeks, idempotency_scope, response_snapshot::text as snapshot
                from loyalty.operation
                where organization_id = ?
                  and idempotency_key = ?
                  and kind = 'PURCHASE'
                  and idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                order by case when status = 'COMPLETED' then 0 else 1 end, created_at
                limit 1
                """)) {
            statement.setObject(1, auth.organizationId);
            statement.setString(2, auth.id.toString());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                String scope = rows.getString("idempotency_scope");
                return new Operation(
                        rows.getObject("id", UUID.class),
                        rows.getString("status"),
                        rows.getLong("gross_kopeks"),
                        "PURCHASE_STAMPS".equals(scope) ? "STAMPS" : "POINTS",
                        rows.getString("snapshot"));
            }
        }
    }

    private static Auth lockAuth(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                select id, organization_id, location_id, membership_id, customer_id, staff_user_id,
                       staff_session_id, status, expires_at, operation_id, idempotency_key, request_hash,
                       gross_kopeks, program_type, response_snapshot::text as snapshot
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
                        rows.getString("idempotency_key"),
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

    private static boolean markExpired(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                update loyalty.purchase_authorization a
                set status = 'EXPIRED', expired_at = clock_timestamp(),
                    idempotency_key = null, request_hash = null, gross_kopeks = null
                where a.id = ? and a.status = 'ACTIVE'
                  and not exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status in ('COMPLETED', 'PENDING')
                  )
                """)) {
            statement.setObject(1, id);
            return statement.executeUpdate() == 1;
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
                update loyalty.purchase_authorization a
                set status = 'EXPIRED', expired_at = clock_timestamp(),
                    idempotency_key = null, request_hash = null, gross_kopeks = null
                where a.staff_session_id = :session
                  and a.status = 'ACTIVE'
                  and a.expires_at <= clock_timestamp()
                  and not exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status in ('COMPLETED', 'PENDING')
                  )
                """)
                .param("session", sessionId)
                .update();
    }

    private void expireIfDue(StaffPrincipal principal, UUID authorizationId) {
        jdbc.sql("""
                update loyalty.purchase_authorization a
                set status = 'EXPIRED', expired_at = clock_timestamp(),
                    idempotency_key = null, request_hash = null, gross_kopeks = null
                where a.id = :id
                  and a.staff_session_id = :session
                  and a.staff_user_id = :staff
                  and a.status = 'ACTIVE'
                  and a.expires_at <= clock_timestamp()
                  and not exists (
                      select 1 from loyalty.operation op
                      where op.organization_id = a.organization_id
                        and op.idempotency_key = a.id::text
                        and op.kind = 'PURCHASE'
                        and op.idempotency_scope in ('PURCHASE_POINTS', 'PURCHASE_STAMPS')
                        and op.status in ('COMPLETED', 'PENDING')
                  )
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
        if (snapshot == null) {
            return null;
        }
        String marker = "\"" + name + "\"";
        int at = snapshot.indexOf(marker);
        if (at < 0) {
            return null;
        }
        int index = at + marker.length();
        while (index < snapshot.length() && Character.isWhitespace(snapshot.charAt(index))) {
            index++;
        }
        if (index >= snapshot.length() || snapshot.charAt(index) != ':') {
            return null;
        }
        index++;
        while (index < snapshot.length() && Character.isWhitespace(snapshot.charAt(index))) {
            index++;
        }
        int end = index;
        while (end < snapshot.length() && snapshot.charAt(end) != ',' && snapshot.charAt(end) != '}') {
            end++;
        }
        String value = snapshot.substring(index, end).trim();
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
            long remainingSeconds,
            UUID operationId,
            String programType,
            Long grossKopeks,
            Long pointsEarned,
            Integer stampsEarned,
            Long balance,
            Boolean replayed) {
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
            String clientKey,
            byte[] requestHash,
            long grossKopeks,
            String programType,
            Long pointsEarned,
            Integer stampsEarned,
            Long balance) {
    }

    private record Operation(UUID id, String status, long grossKopeks, String programType, String snapshot) {
    }
}
