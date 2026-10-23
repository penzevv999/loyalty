package dev.loyalty.platform.identity.membercontext;

import java.time.Instant;
import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;

public final class MemberContextCommands {

    private MemberContextCommands() {
    }

    public record OpenChallenge(
            StaffPrincipal principal,
            UUID organizationId,
            UUID locationId,
            UUID membershipId,
            UUID credentialId,
            String purpose) {
    }

    public record OpenedChallenge(UUID challengeId, byte[] nonce, Instant expiresAt, long credentialEpoch) {

        @Override
        public String toString() {
            return "OpenedChallenge[redacted]";
        }
    }

    public record IssueContext(
            StaffPrincipal principal,
            UUID organizationId,
            UUID locationId,
            UUID membershipId,
            UUID challengeId,
            String purpose,
            byte[] nonce,
            byte[] proof) {

        @Override
        public String toString() {
            return "IssueContext[redacted]";
        }
    }

    public record IssuedMemberContext(
            UUID contextId, String token, Instant expiresAt, long credentialEpoch) {

        @Override
        public String toString() {
            return "IssuedMemberContext[redacted]";
        }
    }

    public record ContextUse(
            StaffPrincipal principal,
            UUID organizationId,
            UUID locationId,
            UUID membershipId,
            String token) {

        @Override
        public String toString() {
            return "ContextUse[redacted]";
        }
    }
}
