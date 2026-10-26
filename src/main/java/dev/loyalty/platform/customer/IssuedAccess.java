package dev.loyalty.platform.customer;

import java.time.Instant;

public record IssuedAccess(
        CardSubject subject,
        String sessionToken,
        String deviceToken,
        String recoveryCode,
        Instant deviceExpiresAt) {
}
