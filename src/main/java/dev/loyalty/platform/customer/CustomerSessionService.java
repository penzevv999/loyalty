package dev.loyalty.platform.customer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    public CustomerSessionService(
            CustomerCredentialStore store,
            CredentialIssuer issuer,
            CustomerProperties properties,
            PhoneSealer phones,
            RefreshGrace grace) {
        this.store = store;
        this.issuer = issuer;
        this.properties = properties;
        this.phones = phones;
        this.grace = grace;
    }

    @Transactional
    public OpenResult open(String sessionToken, String deviceToken, boolean allowRefresh) {
        byte[] sessionHash = CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES);
        byte[] deviceHash = CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES);
        UUID sessionCustomer = sessionHash == null ? null : store.customerOfSession(sessionHash).orElse(null);
        UUID deviceCustomer = deviceHash == null ? null : store.customerOfDevice(deviceHash).orElse(null);
        lockCustomers(sessionCustomer, deviceCustomer);
        Instant now = store.clockTimestamp();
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
        if (deviceHash == null) {
            return OpenResult.closed();
        }
        CustomerCredentialStore.DeviceGrant grant = store.lockDevice(deviceHash).orElse(null);
        if (grant == null) {
            return OpenResult.closed();
        }
        now = store.clockTimestamp();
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
        byte[] sessionHash = CustomerTokens.sha256(sessionToken, CustomerTokens.SESSION_BYTES);
        byte[] deviceHash = CustomerTokens.sha256(deviceToken, CustomerTokens.SESSION_BYTES);
        UUID sessionCustomer = sessionHash == null ? null : store.customerOfSession(sessionHash).orElse(null);
        UUID deviceCustomer = deviceHash == null ? null : store.customerOfDevice(deviceHash).orElse(null);
        lockCustomers(sessionCustomer, deviceCustomer);
        Instant now = store.clockTimestamp();
        if (deviceCustomer != null) {
            store.revokeSessions(deviceCustomer, now);
            discardAfterCommit(store.revokeChain(deviceHash, now));
        } else if (sessionHash != null) {
            store.revokeSessionHash(sessionHash, now);
        }
        if (sessionCustomer != null && deviceCustomer != null && !sessionCustomer.equals(deviceCustomer)) {
            store.revokeSessionHash(sessionHash, now);
        }
        store.event(null, deviceCustomer != null ? deviceCustomer : sessionCustomer, "LOGOUT");
    }

    @Transactional
    public RecoveryResult recover(String code, String remoteAddress) {
        if (!phones.ready()) {
            return RecoveryResult.failed();
        }
        byte[] ip = phones.ipHmac(remoteAddress);
        if (store.recentFailures(ip, store.clockTimestamp().minus(properties.getRecoveryWindow()))
                >= properties.getRecoveryMaxFailures()) {
            return RecoveryResult.failed();
        }
        String compact = code == null ? "" : code.replaceAll("\\s", "");
        byte[] hash = CustomerTokens.sha256(compact, CustomerTokens.RECOVERY_BYTES);
        if (hash == null) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        UUID customerId = store.customerOfRecovery(hash).orElse(null);
        if (customerId != null) {
            store.lockCustomer(customerId);
        }
        Instant now = store.clockTimestamp();
        CustomerCredentialStore.RecoveryRow row = store.lockRecovery(hash).orElse(null);
        if (row == null || row.consumedAt() != null) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        if (customerId == null || !customerId.equals(row.customerId())) {
            store.lockCustomer(row.customerId());
            now = store.clockTimestamp();
            row = store.lockRecovery(hash).orElse(null);
            if (row == null || row.consumedAt() != null) {
                store.recordAttempt(ip, "FAIL");
                store.event(null, null, "RECOVERY_FAIL");
                return RecoveryResult.failed();
            }
        }
        CardSubject subject = store.membershipFor(row.customerId()).orElse(null);
        if (subject == null || store.consumeRecovery(row.id(), now) != 1) {
            store.recordAttempt(ip, "FAIL");
            store.event(null, null, "RECOVERY_FAIL");
            return RecoveryResult.failed();
        }
        discardAfterCommit(store.revokeAll(row.customerId(), now));
        IssuedAccess access = issuer.issue(row.customerId(), subject, now);
        store.recordAttempt(ip, "SUCCESS");
        store.event(subject.organizationId(), row.customerId(), "RECOVERY_OK");
        return RecoveryResult.restored(access);
    }

    private OpenResult revoked(CustomerCredentialStore.DeviceGrant grant, byte[] deviceHash, Instant now, boolean allowRefresh) {
        boolean inGrace = grant.graceUntil() != null && now.isBefore(grant.graceUntil()) && grant.replacedBy() != null;
        if (inGrace) {
            CustomerCredentialStore.DeviceGrant successor = store.lockDeviceById(grant.replacedBy()).orElse(null);
            now = store.clockTimestamp();
            boolean successorLive = successor != null
                    && successor.revokedAt() == null
                    && now.isBefore(successor.absoluteExpiresAt())
                    && now.isBefore(successor.idleExpiresAt())
                    && grant.graceUntil() != null
                    && now.isBefore(grant.graceUntil());
            if (!successorLive) {
                grace.discard(deviceHash);
                return OpenResult.closed();
            }
            if (!allowRefresh) {
                return OpenResult.continueOnDevice();
            }
            String successorToken = grace.token(deviceHash, now);
            CardSubject subject = store.eligible(
                    successor.customerId(), successor.organizationId(), successor.membershipId()).orElse(null);
            if (successorToken == null || subject == null) {
                return successorToken == null ? OpenResult.continueOnDevice() : OpenResult.closed();
            }
            String sessionToken = insertSession(successor, subject, now);
            return OpenResult.refreshed(subject, sessionToken, successorToken, successor.absoluteExpiresAt());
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
        store.revokePresentationsOfUnusableSessions(grant.customerId(), now);
        return sessionToken;
    }

    private void lockCustomers(UUID first, UUID second) {
        UUID[] ids = Arrays.stream(new UUID[] {first, second})
                .filter(id -> id != null)
                .distinct()
                .sorted()
                .toArray(UUID[]::new);
        for (UUID id : ids) {
            store.lockCustomer(id);
        }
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

    private void discardAfterCommit(List<byte[]> hashes) {
        if (hashes == null || hashes.isEmpty()) {
            return;
        }
        List<byte[]> copy = new ArrayList<>(hashes);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            copy.forEach(grace::discard);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                copy.forEach(grace::discard);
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
