package dev.loyalty.platform.customer;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerRegistrationService {

    private final CustomerProperties properties;
    private final PhoneSealer phones;
    private final CustomerCredentialStore store;
    private final CredentialIssuer issuer;
    private final java.time.Clock clock;

    public CustomerRegistrationService(
            CustomerProperties properties,
            PhoneSealer phones,
            CustomerCredentialStore store,
            CredentialIssuer issuer,
            java.time.Clock clock) {
        this.properties = properties;
        this.phones = phones;
        this.store = store;
        this.issuer = issuer;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public java.util.Optional<String> cafeName(String code) {
        if (!properties.getRegistration().isEnabled()
                || properties.getRegistration().getSmsOtp().isEnabled()
                || !EnrollmentCodes.acceptable(code)) {
            return java.util.Optional.empty();
        }
        return store.findEnrollment(code).filter(CustomerCredentialStore.Enrollment::open)
                .map(CustomerCredentialStore.Enrollment::displayName);
    }

    @Transactional
    public RegistrationResult register(String code, String phone, boolean consent) {
        if (!properties.getRegistration().isEnabled() || !phones.ready() || !EnrollmentCodes.acceptable(code)) {
            return RegistrationResult.closed();
        }
        if (properties.getRegistration().getSmsOtp().isEnabled()) {
            return RegistrationResult.otp();
        }
        CustomerCredentialStore.Enrollment enrollment = store.lockEnrollment(code)
                .filter(CustomerCredentialStore.Enrollment::open)
                .orElse(null);
        if (enrollment == null) {
            return RegistrationResult.closed();
        }
        if (!consent) {
            return RegistrationResult.consent();
        }
        java.util.Optional<String> e164 = E164Phone.normalize(phone);
        if (e164.isEmpty()) {
            return RegistrationResult.phone();
        }
        // The phone is an unverified claim. It is never used to find or join an existing customer.
        UUID customerId = UUID.randomUUID();
        UUID membershipId = UUID.randomUUID();
        Instant now = clock.instant();
        store.insertCustomer(customerId);
        store.insertMembership(membershipId, enrollment.organizationId(), customerId);
        store.insertClaim(UUID.randomUUID(), customerId, enrollment.organizationId(), phones.lookup(e164.get()), phones.encrypt(e164.get()));
        store.insertConsent(customerId, now);
        IssuedAccess access = issuer.issue(customerId, new CardSubject(enrollment.organizationId(), membershipId), now);
        store.event(enrollment.organizationId(), customerId, "REGISTERED");
        return RegistrationResult.created(access, enrollment.displayName());
    }

    public record RegistrationResult(Kind kind, IssuedAccess access, String cafeName) {
        public enum Kind { CREATED, CLOSED, OTP, PHONE, CONSENT }

        static RegistrationResult closed() { return new RegistrationResult(Kind.CLOSED, null, null); }
        static RegistrationResult otp() { return new RegistrationResult(Kind.OTP, null, null); }
        static RegistrationResult phone() { return new RegistrationResult(Kind.PHONE, null, null); }
        static RegistrationResult consent() { return new RegistrationResult(Kind.CONSENT, null, null); }
        static RegistrationResult created(IssuedAccess access, String cafeName) {
            return new RegistrationResult(Kind.CREATED, access, cafeName);
        }
    }
}
