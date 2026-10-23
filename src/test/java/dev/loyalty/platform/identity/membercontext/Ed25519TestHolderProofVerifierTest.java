package dev.loyalty.platform.identity.membercontext;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Ed25519TestHolderProofVerifierTest {

    @Test
    void validProofSucceedsAndTamperWrongKeyOrPurposeFails() {
        Ed25519TestHolderProofVerifier holder = Ed25519TestHolderProofVerifier.generate();
        Ed25519TestHolderProofVerifier other = Ed25519TestHolderProofVerifier.generate();
        ProofCheck check = sample(holder.publicKey(), MemberContextIssuer.PURPOSE);
        byte[] proof = holder.sign(check);
        ProofCheck signed = withProof(check, proof);

        assertThat(holder.verifies(signed)).isTrue();

        byte[] tampered = proof.clone();
        tampered[0] ^= 0x01;
        assertThat(holder.verifies(withProof(check, tampered))).isFalse();
        assertThat(holder.verifies(copy(check, other.publicKey(), check.purpose(), proof))).isFalse();
        assertThat(other.verifies(copy(check, other.publicKey(), check.purpose(), proof))).isFalse();
        assertThat(holder.verifies(copy(check, holder.publicKey(), "OTHER", proof))).isFalse();
        assertThat(new FailClosedHolderProofVerifier().verifies(signed)).isFalse();
        assertThat(signed.toString()).doesNotContain(new String(check.nonce()));
    }

    private static ProofCheck copy(ProofCheck check, byte[] publicKey, String purpose, byte[] proof) {
        return new ProofCheck(
                check.challengeId(),
                purpose,
                check.organizationId(),
                check.membershipId(),
                check.credentialId(),
                check.credentialEpoch(),
                check.nonce(),
                check.nonceSha256(),
                publicKey,
                "Ed25519",
                proof);
    }

    private static ProofCheck sample(byte[] publicKey, String purpose) {
        byte[] nonce = new byte[32];
        nonce[0] = 7;
        return new ProofCheck(
                UUID.randomUUID(),
                purpose,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                1,
                nonce,
                sha(nonce),
                publicKey,
                "Ed25519",
                new byte[0]);
    }

    private static ProofCheck withProof(ProofCheck check, byte[] proof) {
        return new ProofCheck(
                check.challengeId(),
                check.purpose(),
                check.organizationId(),
                check.membershipId(),
                check.credentialId(),
                check.credentialEpoch(),
                check.nonce(),
                check.nonceSha256(),
                check.verificationKey(),
                check.keyAlgorithm(),
                proof);
    }

    private static byte[] sha(byte[] value) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(value);
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
