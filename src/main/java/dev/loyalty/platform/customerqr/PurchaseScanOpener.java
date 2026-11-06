package dev.loyalty.platform.customerqr;

import java.time.Instant;
import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;

/**
 * Inserts one purchase authorization in the caller's transaction after a QR consume.
 * The implementation lives outside this package so the QR module does not depend on it.
 */
public interface PurchaseScanOpener {

    Opened open(
            StaffPrincipal principal,
            UUID presentationId,
            UUID organizationId,
            UUID customerId,
            UUID membershipId,
            UUID locationId);

    record Opened(UUID authorizationId, Instant expiresAt) {
    }
}
