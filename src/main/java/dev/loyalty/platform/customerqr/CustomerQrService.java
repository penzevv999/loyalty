package dev.loyalty.platform.customerqr;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;

import dev.loyalty.platform.customer.CustomerCredentialStore;
import dev.loyalty.platform.customer.CustomerProperties;
import dev.loyalty.platform.customer.CustomerTokens;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.webcard.LocalDemoFixture;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer QR identifies one presentation of a membership. It is not a CustomerSession,
 * not a StaffSession, and not a HolderProofVerifier decision.
 *
 * <p>Issuance and consume do not use one lock sequence. After the unlocked hash lookup:
 * issuance locks {@code customers.customer}, then {@code customers.customer_session},
 * and inserts the presentation without locking that new row or a staff session.
 * Consume locks {@code customers.customer}, then {@code customers.customer_qr_presentation},
 * then {@code customers.customer_session}, then {@code identity.staff_session}.
 * Organization and role rows are read without locks so this path does not invert
 * MemberContext's organization-before-customer order. Expiry is
 * {@code min(issuedAt + configured TTL, customerSession.expiresAt)} using
 * {@code clock_timestamp()} only after those locks. Less than one second of session
 * life does not mint a code. A failed consume rolls back and leaves an unexpired code
 * usable. Consume does not write a loyalty balance, ledger, stamp, reward, operation, or outbox row.
 * A requested purchase authorization is inserted in this same transaction and rolls back with it.
 */
@Service
public class CustomerQrService {

    private final CustomerQrStore qr;
    private final CustomerCredentialStore credentials;
    private final CustomerProperties customers;
    private final StaffScannerProperties staff;
    private final ObjectProvider<PurchaseScanOpener> purchases;

    public CustomerQrService(
            CustomerQrStore qr,
            CustomerCredentialStore credentials,
            CustomerProperties customers,
            StaffScannerProperties staff,
            ObjectProvider<PurchaseScanOpener> purchases) {
        this.qr = qr;
        this.credentials = credentials;
        this.customers = customers;
        this.staff = staff;
        this.purchases = purchases;
    }

    @Transactional(readOnly = true)
    public List<LocationChoice> locations(StaffPrincipal principal) {
        if (principal == null || !staff.getQrScan().isEnabled()) {
            return List.of();
        }
        return qr.assignedLocations(principal.staffUserId()).stream()
                .map(location -> new LocationChoice(location.id(), location.label()))
                .toList();
    }

    @Transactional
    public IssuedQr issue(String sessionToken) {
        if (!customers.getQr().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR is disabled");
        }
        Duration ttl = customers.getQr().getTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "QR is unavailable");
        }
        byte[] sessionHash = CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES);
        if (sessionHash == null) {
            throw closed();
        }
        UUID customerId = credentials.customerOfSession(sessionHash).orElse(null);
        if (customerId == null) {
            throw closed();
        }
        credentials.lockCustomer(customerId);
        CustomerQrStore.SessionState session = qr.lockSessionByHash(sessionHash).orElse(null);
        Instant now = credentials.clockTimestamp();
        if (!usable(session, customerId, now)) {
            throw closed();
        }
        Duration remaining = Duration.between(now, session.expiresAt());
        if (remaining.compareTo(Duration.ofSeconds(1)) < 0) {
            throw closed();
        }
        if (!qr.membershipAcceptsIdentification(session.organizationId(), session.customerId(), session.membershipId())
                || LocalDemoFixture.isCanonical(session.organizationId(), session.membershipId())) {
            throw DomainFailure.of(403, "QR_UNAVAILABLE", "QR is unavailable");
        }
        Instant configuredEnd = now.plus(ttl);
        Instant expiresAt = configuredEnd.isBefore(session.expiresAt()) ? configuredEnd : session.expiresAt();
        // The session ends first. Do not schedule another issue into that same dying session.
        boolean sessionBound = !configuredEnd.isBefore(session.expiresAt());
        Duration effective = Duration.between(now, expiresAt);
        enforceRate(session.id(), now);
        qr.revokeActive(session.id(), now);
        QrPayload.Parsed payload = QrPayload.issue();
        try {
            qr.insert(UUID.randomUUID(), session, payload.hash(), now, expiresAt);
        } catch (DataAccessException ex) {
            throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "QR is unavailable");
        }
        credentials.event(session.organizationId(), session.customerId(), "QR_ISSUED");
        Duration refresh = sessionBound ? Duration.ZERO : refreshAfter(effective);
        return new IssuedQr(
                QrPng.encode(payload.text()),
                expiresAt,
                now,
                effective.toSeconds(),
                refresh.toSeconds());
    }

    /**
     * Authorized staff receive a specific failure. Everyone else receives the same
     * rejection, whether the code is unknown, foreign, or the caller has no barista assignment.
     * Identifiers supplied by the caller are ignored.
     */
    @Transactional
    public Scan consume(StaffPrincipal principal, String payloadText, UUID locationId) {
        return consume(principal, payloadText, locationId, false);
    }

    /**
     * {@code openPurchase} asks for one purchase authorization in this same transaction.
     * Bearer verification passes false and never opens one.
     */
    @Transactional
    public Scan consume(StaffPrincipal principal, String payloadText, UUID locationId, boolean openPurchase) {
        if (!customers.getQr().isEnabled() || !staff.getQrScan().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR scanning is disabled");
        }
        if (locationId == null) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        QrPayload.Parsed payload = QrPayload.parse(payloadText).orElse(null);
        if (payload == null) {
            throw rejected();
        }
        UUID customerId = qr.customerOfToken(payload.hash()).orElse(null);
        if (customerId == null) {
            throw rejected();
        }
        credentials.lockCustomer(customerId);
        CustomerQrStore.Presentation presentation = qr.lockPresentation(payload.hash()).orElse(null);
        if (presentation == null || !customerId.equals(presentation.customerId())) {
            throw rejected();
        }
        CustomerQrStore.SessionState session = qr.lockSession(presentation.sessionId()).orElse(null);
        if (principal == null) {
            throw rejected();
        }
        qr.lockStaffSession(principal.sessionId());
        Instant now = credentials.clockTimestamp();
        if (!customers.getQr().isEnabled() || !staff.getQrScan().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR scanning is disabled");
        }
        boolean allowed = qr.staffCanScan(
                principal.staffUserId(), principal.sessionId(), presentation.organizationId(), locationId, now);
        if (!allowed) {
            throw rejected();
        }
        if (presentation.consumedAt() != null) {
            throw DomainFailure.of(409, "QR_CONSUMED", "QR was already used");
        }
        if (presentation.revokedAt() != null || session == null || session.revokedAt() != null
                || !session.customerId().equals(presentation.customerId())
                || !session.membershipId().equals(presentation.membershipId())) {
            throw DomainFailure.of(422, "QR_REVOKED", "QR was revoked");
        }
        if (!now.isBefore(presentation.expiresAt()) || !now.isBefore(session.expiresAt())) {
            throw DomainFailure.of(422, "QR_EXPIRED", "QR has expired");
        }
        if (!qr.membershipAcceptsIdentification(
                presentation.organizationId(), presentation.customerId(), presentation.membershipId())) {
            throw DomainFailure.of(422, "QR_INACTIVE", "Membership is not active");
        }
        if (LocalDemoFixture.isCanonical(presentation.organizationId(), presentation.membershipId())) {
            throw rejected();
        }
        int updated = qr.consume(presentation.id(), principal.sessionId(), locationId, now);
        if (updated != 1) {
            throw DomainFailure.of(409, "QR_CONSUMED", "QR was already used");
        }
        credentials.event(presentation.organizationId(), presentation.customerId(), "QR_CONSUMED");
        PurchaseScanOpener.Opened opened = null;
        if (openPurchase) {
            PurchaseScanOpener opener = purchases.getIfAvailable();
            if (opener == null) {
                throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Purchase authorization is unavailable");
            }
            opened = opener.open(
                    principal,
                    presentation.id(),
                    presentation.organizationId(),
                    presentation.customerId(),
                    presentation.membershipId(),
                    locationId);
        }
        return new Scan(
                true,
                presentation.membershipId(),
                presentation.organizationId(),
                "ACTIVE",
                locationId,
                qr.organizationName(presentation.organizationId()).orElse(""),
                opened == null ? null : opened.authorizationId(),
                opened == null ? null : opened.expiresAt());
    }

    private void enforceRate(UUID sessionId, Instant now) {
        CustomerProperties.Qr rules = customers.getQr();
        Duration minInterval = rules.getMinInterval();
        if (minInterval != null && minInterval.isPositive()) {
            Instant latest = qr.latestIssuedAt(sessionId).orElse(null);
            if (latest != null && now.isBefore(latest.plus(minInterval))) {
                throw DomainFailure.of(429, "QR_RATE_LIMITED", "QR is temporarily limited");
            }
        }
        Duration window = rules.getRateWindow();
        int max = rules.getMaxPerWindow();
        if (window != null && window.isPositive() && max > 0
                && qr.issuedSince(sessionId, now.minus(window)) >= max) {
            throw DomainFailure.of(429, "QR_RATE_LIMITED", "QR is temporarily limited");
        }
    }

    private Duration refreshAfter(Duration ttl) {
        Duration refresh = customers.getQr().getRefreshAfter();
        if (refresh == null || !refresh.isPositive() || refresh.compareTo(ttl) >= 0) {
            Duration half = ttl.dividedBy(2);
            return half.isZero() ? Duration.ofSeconds(1) : half;
        }
        return refresh;
    }

    private static boolean usable(CustomerQrStore.SessionState session, UUID customerId, Instant now) {
        return session != null
                && customerId.equals(session.customerId())
                && session.revokedAt() == null
                && now.isBefore(session.expiresAt());
    }

    private static DomainFailure closed() {
        return DomainFailure.of(403, "SESSION_CLOSED", "Customer session is closed");
    }

    private static DomainFailure rejected() {
        return DomainFailure.of(400, "QR_REJECTED", "QR was not accepted");
    }

    public record IssuedQr(
            byte[] png,
            Instant expiresAt,
            Instant serverTime,
            long ttlSeconds,
            long refreshAfterSeconds) {
    }

    public record LocationChoice(UUID id, String label) {
    }

    public record Scan(
            boolean identified,
            UUID membershipId,
            UUID organizationId,
            String membershipState,
            UUID locationId,
            String organizationName,
            UUID purchaseAuthorizationId,
            Instant purchaseExpiresAt) {
    }
}
