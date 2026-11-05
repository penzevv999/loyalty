package dev.loyalty.platform.staffbrowser;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.infrastructure.audit.AuditWriter;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Browser adapter over the existing staff credential check and {@code StaffSession}.
 *
 * <p>Login reuses {@link StaffIdentityService#login}. A session is kept for the browser only when
 * the account has an active BARISTA role in an approved organization. The opaque token is the
 * StaffSession secret; this service stores no password and no second long-lived credential.
 *
 * <p>Idle timeout is browser-only. When it elapses, or the BARISTA role is gone, this adapter
 * revokes that same StaffSession. Absolute lifetime stays the eight hours already written by
 * {@code StaffIdentityService}. Customer sessions are never read here.
 *
 * <p>Location choice is saved on the browser row and checked again against active assignments.
 * The stored id is not permission. QR consume still uses the accepted staff/location check.
 * The scanner on/off flag is read as a property so this package does not depend on the QR types.
 * Lock order here is the browser row, then {@code identity.staff_session} inside logout.
 * QR consume locks the staff session and does not lock this row, so the two paths do not invert.
 */
@Service
public class StaffBrowserService {

    private final JdbcClient jdbc;
    private final StaffIdentityService identity;
    private final StaffBrowserProperties properties;
    private final boolean qrScanEnabled;
    private final AuditWriter audit;
    private final java.time.Clock clock;
    private final TransactionTemplate transactions;

    public StaffBrowserService(
            JdbcClient jdbc,
            StaffIdentityService identity,
            StaffBrowserProperties properties,
            @Value("${loyalty.staff.qr-scan.enabled:false}") boolean qrScanEnabled,
            AuditWriter audit,
            java.time.Clock clock,
            org.springframework.transaction.PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.identity = identity;
        this.properties = properties;
        this.qrScanEnabled = qrScanEnabled;
        this.audit = audit;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactions);
    }

    public StaffIdentityService.IssuedSession login(String username, String password) {
        StaffIdentityService.IssuedSession session = identity.login(username, password);
        boolean accepted;
        try {
            accepted = Boolean.TRUE.equals(transactions.execute(status -> accept(session)));
        } catch (RuntimeException ex) {
            discard(session.accessToken());
            throw ex;
        }
        if (!accepted) {
            discard(session.accessToken());
            throw DomainFailure.of(401, "INVALID_CREDENTIALS", "Invalid credentials");
        }
        return session;
    }

    /**
     * Returns the staff principal for a browser cookie, or empty when the cookie is missing,
     * tampered, expired, revoked, idle, or no longer a BARISTA session. Fail-closed: a non-positive
     * idle timeout rejects every browser cookie. Does not accept a CustomerSession token.
     */
    public java.util.Optional<StaffPrincipal> open(String token) {
        if (token == null || token.isBlank() || !idleConfigured()) {
            return java.util.Optional.empty();
        }
        StaffPrincipal principal;
        try {
            principal = identity.requireBearer(token);
        } catch (DomainFailure ex) {
            return java.util.Optional.empty();
        }
        return transactions.execute(status -> refresh(principal, token));
    }

    /**
     * Builds the workplace. A single location is stored only when this session has never chosen one.
     * A saved location that is no longer allowed stays stored until the barista posts a new choice.
     * This request does not replace that choice with another location.
     */
    @Transactional
    public WorkspaceView workspace(StaffPrincipal principal) {
        List<Place> places = places(principal.staffUserId());
        Selection selection = selection(principal.sessionId());
        Place selected = selectedPlace(places, selection.locationId());
        boolean invalidated = selection.locationId() != null && selected == null;
        if (selection.locationId() == null && places.size() == 1) {
            selected = places.get(0);
            saveSelection(principal.sessionId(), selected.locationId());
        }
        String organizationName;
        String locationLabel;
        boolean choose = selected == null && !places.isEmpty() && (invalidated || places.size() > 1);
        if (selected != null) {
            organizationName = selected.organizationName();
            locationLabel = selected.locationName();
        } else if (invalidated) {
            organizationName = places.isEmpty()
                    ? properties.getUi().getWorkspaceTitle()
                    : places.get(0).organizationName();
            locationLabel = properties.getUi().getSelectionInvalid();
        } else if (places.isEmpty()) {
            organizationName = properties.getUi().getWorkspaceTitle();
            locationLabel = "";
        } else {
            organizationName = properties.getUi().getSeveralOrganizations();
            locationLabel = properties.getUi().getChooseLocation();
        }
        boolean oneOrganization = places.stream().map(Place::organizationId).distinct().count() <= 1 && !places.isEmpty();
        if (selected == null && oneOrganization) {
            organizationName = places.get(0).organizationName();
        }
        return new WorkspaceView(
                organizationName,
                properties.getUi().getRole(),
                locationLabel,
                sessionStatus(selection.expiresAt(), selection.lastActivityAt()),
                qrScanEnabled && selected != null,
                choose || (places.size() > 1 && selected != null),
                places,
                selected == null ? null : selected.locationId(),
                places.isEmpty());
    }

    /**
     * Location the browser scanner may show. The saved id is re-checked against active assignments.
     * A single available location is stored when nothing is selected yet. A stale or missing choice
     * is empty: the scanner must not fall back to another location.
     */
    @Transactional
    public java.util.Optional<Place> selectedScanPlace(StaffPrincipal principal) {
        return resolveScanPlace(principal);
    }

    /**
     * Location passed to QR consume for a browser scan. A client location id is accepted only when
     * it equals the saved choice. It cannot switch the workplace. Missing or revoked choice fails
     * closed before consume.
     */
    @Transactional
    public UUID requireScanLocation(StaffPrincipal principal, UUID requestedLocationId) {
        Place place = resolveScanPlace(principal).orElseThrow(() ->
                DomainFailure.of(409, "LOCATION_REQUIRED", "Location selection is required"));
        if (requestedLocationId != null && !requestedLocationId.equals(place.locationId())) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
        return place.locationId();
    }

    private java.util.Optional<Place> resolveScanPlace(StaffPrincipal principal) {
        if (principal == null || lockRow(principal.sessionId()).isEmpty()) {
            throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
        }
        List<Place> places = places(principal.staffUserId());
        Selection selection = selection(principal.sessionId());
        if (selection.locationId() == null && places.size() == 1) {
            saveSelection(principal.sessionId(), places.get(0).locationId());
            return java.util.Optional.of(places.get(0));
        }
        return java.util.Optional.ofNullable(selectedPlace(places, selection.locationId()));
    }

    @Transactional
    public void selectLocation(StaffPrincipal principal, UUID locationId) {
        if (locationId == null || places(principal.staffUserId()).stream().noneMatch(place -> locationId.equals(place.locationId()))) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Access denied");
        }
        saveSelection(principal.sessionId(), locationId);
    }

    private java.util.Optional<StaffPrincipal> refresh(StaffPrincipal principal, String token) {
        BrowserRow row = lockRow(principal.sessionId()).orElse(null);
        if (row == null || !row.staffUserId().equals(principal.staffUserId())) {
            return java.util.Optional.empty();
        }
        Instant now = clock.instant();
        if (!activityFresh(row.lastActivityAt(), now) || !hasActiveBarista(principal.staffUserId())) {
            identity.logout(token);
            return java.util.Optional.empty();
        }
        jdbc.sql("""
                update identity.staff_browser_session
                set last_activity_at = :now
                where staff_session_id = :id
                """)
                .param("now", offset(now))
                .param("id", principal.sessionId())
                .update();
        return java.util.Optional.of(principal);
    }

    private boolean accept(StaffIdentityService.IssuedSession session) {
        StaffPrincipal principal = identity.requireBearer(session.accessToken());
        if (!hasActiveBarista(principal.staffUserId())) {
            audit.append(null, principal.staffUserId(), "SESSION_LOGIN_FAIL", "STAFF_USER", principal.staffUserId(), UUID.randomUUID());
            return false;
        }
        Instant now = clock.instant();
        jdbc.sql("""
                insert into identity.staff_browser_session
                    (staff_session_id, staff_user_id, last_activity_at, created_at)
                values (:sessionId, :userId, :now, :now)
                """)
                .param("sessionId", principal.sessionId())
                .param("userId", principal.staffUserId())
                .param("now", offset(now))
                .update();
        return true;
    }

    private void discard(String token) {
        try {
            identity.logout(token);
        } catch (RuntimeException ignored) {
            // The credential check already committed. Revocation is best-effort if it fails closed later.
        }
    }

    private boolean hasActiveBarista(UUID staffUserId) {
        Integer count = jdbc.sql("""
                select count(*)
                from organizations.staff_role sr
                join organizations.organization o on o.id = sr.organization_id
                where sr.staff_user_id = :id
                  and sr.role = 'BARISTA'
                  and sr.status = 'ACTIVE'
                  and o.approval_status = 'APPROVED'
                """)
                .param("id", staffUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private List<Place> places(UUID staffUserId) {
        return jdbc.sql("""
                select o.id as organization_id, o.display_name, l.id as location_id, l.name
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
                .query((rs, row) -> new Place(
                        rs.getObject("organization_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getObject("location_id", UUID.class),
                        rs.getString("name")))
                .list();
    }

    private java.util.Optional<BrowserRow> lockRow(UUID sessionId) {
        return jdbc.sql("""
                select staff_user_id, last_activity_at
                from identity.staff_browser_session
                where staff_session_id = :id
                for update
                """)
                .param("id", sessionId)
                .query((rs, row) -> new BrowserRow(
                        rs.getObject("staff_user_id", UUID.class),
                        rs.getObject("last_activity_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    private Selection selection(UUID sessionId) {
        return jdbc.sql("""
                select s.expires_at, b.last_activity_at, b.selected_location_id
                from identity.staff_session s
                join identity.staff_browser_session b on b.staff_session_id = s.id
                where s.id = :id
                """)
                .param("id", sessionId)
                .query((rs, row) -> new Selection(
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("last_activity_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("selected_location_id", UUID.class)))
                .optional()
                .orElseThrow(() -> DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required"));
    }

    private static Place selectedPlace(List<Place> places, UUID locationId) {
        if (locationId == null) {
            return null;
        }
        return places.stream().filter(place -> locationId.equals(place.locationId())).findFirst().orElse(null);
    }

    private void saveSelection(UUID sessionId, UUID locationId) {
        jdbc.sql("""
                update identity.staff_browser_session
                set selected_location_id = :locationId
                where staff_session_id = :id
                """)
                .param("locationId", locationId)
                .param("id", sessionId)
                .update();
    }

    private String sessionStatus(Instant expiresAt, Instant lastActivityAt) {
        Instant now = clock.instant();
        Instant idleEnd = idleConfigured() ? lastActivityAt.plus(properties.getIdleTimeout()) : now;
        Instant deadline = expiresAt.isBefore(idleEnd) ? expiresAt : idleEnd;
        long minutes = Math.max(0, Duration.between(now, deadline).toMinutes());
        return properties.getUi().getSessionStatus().replace("{minutes}", Long.toString(minutes));
    }

    private boolean activityFresh(Instant lastActivityAt, Instant now) {
        if (!idleConfigured()) {
            return false;
        }
        return now.isBefore(lastActivityAt.plus(properties.getIdleTimeout()));
    }

    private boolean idleConfigured() {
        Duration idle = properties.getIdleTimeout();
        return idle != null && idle.isPositive();
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    public record Place(UUID organizationId, String organizationName, UUID locationId, String locationName) {
    }

    public record WorkspaceView(
            String organizationName,
            String roleLabel,
            String locationLabel,
            String sessionStatus,
            boolean scanEnabled,
            boolean chooseLocation,
            List<Place> places,
            UUID selectedLocationId,
            boolean noLocation) {
    }

    private record BrowserRow(UUID staffUserId, Instant lastActivityAt) {
    }

    private record Selection(Instant expiresAt, Instant lastActivityAt, UUID locationId) {
    }
}
