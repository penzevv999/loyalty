package dev.loyalty.platform.customer;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

@Component
public class CredentialIssuer {

    private final CustomerCredentialStore store;
    private final CustomerProperties properties;

    public CredentialIssuer(CustomerCredentialStore store, CustomerProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    public IssuedAccess issue(UUID customerId, CardSubject subject, Instant now) {
        Instant absolute = CustomerAccessPolicy.absoluteExpiry(now, properties.getDeviceAbsoluteTtl());
        return issue(customerId, subject, now, absolute);
    }

    public IssuedAccess issue(UUID customerId, CardSubject subject, Instant now, Instant absoluteExpiresAt) {
        String sessionToken = CustomerTokens.url(CustomerTokens.SESSION_BYTES);
        String deviceToken = CustomerTokens.url(CustomerTokens.SESSION_BYTES);
        String recoveryCode = CustomerTokens.url(CustomerTokens.RECOVERY_BYTES);
        Instant sessionExpiry = CustomerAccessPolicy.sessionExpiry(now, properties.getSessionTtl());
        Instant idle = CustomerAccessPolicy.nextIdle(now, absoluteExpiresAt, properties.getDeviceIdleTtl());
        store.insertSession(
                UUID.randomUUID(),
                customerId,
                subject.organizationId(),
                subject.membershipId(),
                CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES),
                now,
                sessionExpiry);
        store.insertDevice(
                UUID.randomUUID(),
                customerId,
                subject.organizationId(),
                subject.membershipId(),
                CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES),
                now,
                idle,
                absoluteExpiresAt);
        store.insertRecovery(
                UUID.randomUUID(),
                customerId,
                CustomerTokens.sha256(recoveryCode, CustomerTokens.RECOVERY_BYTES),
                now);
        return new IssuedAccess(subject, sessionToken, deviceToken, recoveryCode, absoluteExpiresAt);
    }
}
