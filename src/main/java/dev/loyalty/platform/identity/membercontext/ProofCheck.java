package dev.loyalty.platform.identity.membercontext;

import java.util.UUID;

public record ProofCheck(
        UUID challengeId,
        String purpose,
        UUID organizationId,
        UUID membershipId,
        UUID credentialId,
        long credentialEpoch,
        byte[] nonce,
        byte[] nonceSha256,
        byte[] verificationKey,
        String keyAlgorithm,
        byte[] proof) {

    @Override
    public String toString() {
        return "ProofCheck[redacted]";
    }
}
