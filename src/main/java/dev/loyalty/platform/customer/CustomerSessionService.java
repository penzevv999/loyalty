package dev.loyalty.platform.customer;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class CustomerSessionService {

    private final CustomerCredentialStore store;
    private final CredentialIssuer issuer;
    private final CustomerProperties properties;
    private final PhoneSealer phones;
    private final RefreshGrace grace;
    private final java.time.Clock clock;

    public CustomerSessionService(
            CustomerCredentialStore store,
            CredentialIssuer issuer,
            CustomerProperties properties,
            PhoneSealer phones,
            RefreshGrace grace,
            java.time.Clock clock) {
        this.store = store;
        this.issuer = issuer;
        this.properties = properties;
        this.phones = phones;
        this.grace = grace;
        this.clock = clock;
    }

    @Transactional
    public OpenResult open(String sessionToken, String deviceToken, boolean allowRefresh) {
        Instant now = clock.instant();
        byte[] sessionHash = CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES);
        if (sessionHash != null) {
            CustomerCredentialStore.SessionRow session = store.findSession(sessionHash).orElse(null);
            if (session != null && session.revokedAt() == null && now.isBefore(session.expiresAt())) {
                CardSubject subject = store.eligible(session.customerId(), session.organizationId(), session.membershipId())
                        .orElse(null);
                if (subject != null) {
                    return OpenResult.existing(subject);
                }
            }
        }
        byte[] deviceHash = CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES);
        if (deviceHash == null) {
            return OpenResult.closed();
        }
        CustomerCredentialStore.DeviceGrant grant = store.lockDevice(deviceHash).orElse(null);
        if (grant == null) {
            return OpenResult.closed();
        }
        if (grant.revokedAt() != null) {
            return revoked(grant, deviceHash, now, allowRefresh);
        }
        if (!now.isBefore(grant.absoluteExpiresAt()) || !now.isBefore(grant.idleExpiresAt())) {
            store.revokeDevice(grant.id(), now);
            return OpenResult.closed();
        }
        CardSubject subject = store.eligible(grant.customerId(), grant.organizationId(), grant.membershipId()).orElse(null);
        if (subject == null) {
            store.revokeDevice(grant.id(), now);
            return OpenResult.closed();
        }
        if (!allowRefresh) {
            return OpenResult.continueOnDevice();
        }
        return rotate(grant, deviceHash, subject, now);
    }

    @Transactional
    public void logout(String sessionToken, String deviceToken) {
        Instant now = clock.instant();
        store.revokeSessionHash(CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES), now);
        store.revokeDeviceHash(CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES), now);
        store.event(null, null, "LOGOUT");
    }

    @Transactional
    public RecoveryResult recover(String code, String remoteAddress) {
        if (!phones.ready()) {
            return RecoveryResult.failed();
        }
        Instant now = clock.instant();
        byte[] ip = phones.ipHmac(remoteAddress);
        if (store.recentFailures(ip, now.minus(properties.getRecoveryWindow())) >= properties.getRecoveryMaxFailures()) {
            return RecoveryResult.failed();
        }
        String compact = code == null ? "" : code.replaceAll("\\s", "");
        byte[] hash = CustomerTokens.sha256(compact, CustomerTokens.RECOVERY_BYTES);
        if (hash == null) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        CustomerCredentialStore.RecoveryRow row = store.lockRecovery(hash).orElse(null);
        if (row == null || row.consumedAt() != null) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        CardSubject subject = store.membershipFor(row.customerId()).orElse(null);
        if (subject == null || store.consumeRecovery(row.id(), now) != 1) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        store.revokeAll(row.customerId(), now);
        IssuedAccess access = issuer.issue(row.customerId(), subject, now);
        store.recordAttempt(ip, "SUCCESS");
        store.event(subject.organizationId(), row.customerId(), "RECOVERY_OK");
        return RecoveryResult.restored(access);
    }

    private OpenResult revoked(CustomerCredentialStore.DeviceGrant grant, byte[] deviceHash, Instant now, boolean allowRefresh) {
        boolean inGrace = grant.graceUntil() != null && now.isBefore(grant.graceUntil()) && grant.replacedBy() != null;
        if (inGrace) {
            if (!allowRefresh) {
                return OpenResult.continueOnDevice();
            }
            String successor = grace.token(deviceHash, now);
            CardSubject subject = store.eligible(grant.customerId(), grant.organizationId(), grant.membershipId()).orElse(null);
            if (successor == null || subject == null) {
                return successor == null ? OpenResult.continueOnDevice() : OpenResult.closed();
            }
            String sessionToken = insertSession(grant, subject, now);
            return OpenResult.refreshed(subject, sessionToken, successor, grant.absoluteExpiresAt());
        }
        if (allowRefresh && grant.replacedBy() != null) {
            store.revokeDevice(grant.replacedBy(), now);
            store.event(grant.organizationId(), grant.customerId(), "DEVICE_REPLAY");
        }
        return OpenResult.closed();
    }

    private OpenResult rotate(
            CustomerCredentialStore.DeviceGrant grant, byte[] oldHash, CardSubject subject, Instant now) {
        String deviceToken = CustomerTokens.url(CustomerTokens.SESSION_BYTES);
        UUID successor = UUID.randomUUID();
        Instant idle = CustomerAccessPolicy.nextIdle(now, grant.absoluteExpiresAt(), properties.getDeviceIdleTtl());
        store.insertDevice(
                successor,
                grant.customerId(),
                grant.organizationId(),
                grant.membershipId(),
                CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES),
                now,
                idle,
                grant.absoluteExpiresAt());
        Instant graceUntil = now.plus(properties.getRefreshGrace());
        if (store.markRotated(grant.id(), successor, now, graceUntil) != 1) {
            return OpenResult.closed();
        }
        remember(oldHash, deviceToken, graceUntil);
        String sessionToken = insertSession(grant, subject, now);
        store.event(grant.organizationId(), grant.customerId(), "DEVICE_ROTATED");
        return OpenResult.refreshed(subject, sessionToken, deviceToken, grant.absoluteExpiresAt());
    }

    private String insertSession(CustomerCredentialStore.DeviceGrant grant, CardSubject subject, Instant now) {
        String sessionToken = CustomerTokens.url(CustomerTokens.SESSION_BYTES);
        store.insertSession(
                UUID.randomUUID(),
                grant.customerId(),
                subject.organizationId(),
                subject.membershipId(),
                CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES),
                now,
                CustomerAccessPolicy.sessionExpiry(now, properties.getSessionTtl()));
        return sessionToken;
    }

    private void remember(byte[] oldHash, String deviceToken, Instant until) {
        grace.remember(oldHash, deviceToken, until);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    grace.forget(oldHash, deviceToken);
                }
            }
        });
    }

    public record OpenResult(
            Kind kind, CardSubject subject, String sessionToken, String deviceToken, Instant deviceExpiresAt) {
        public enum Kind { OPEN, CONTINUE, CLOSED }

        static OpenResult existing(CardSubject subject) {
            return new OpenResult(Kind.OPEN, subject, null, null, null);
        }

        static OpenResult refreshed(CardSubject subject, String sessionToken, String deviceToken, Instant deviceExpiresAt) {
            return new OpenResult(Kind.OPEN, subject, sessionToken, deviceToken, deviceExpiresAt);
        }

        static OpenResult continueOnDevice() {
            return new OpenResult(Kind.CONTINUE, null, null, null, null);
        }

        static OpenResult closed() {
            return new OpenResult(Kind.CLOSED, null, null, null, null);
        }
    }

    public record RecoveryResult(boolean restored, IssuedAccess access) {
        static RecoveryResult failed() { return new RecoveryResult(false, null); }
        static RecoveryResult restored(IssuedAccess access) { return new RecoveryResult(true, access); }
    }
}
