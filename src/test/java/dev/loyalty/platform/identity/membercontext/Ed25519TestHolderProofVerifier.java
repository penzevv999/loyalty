package dev.loyalty.platform.identity.membercontext;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.UUID;

public final class Ed25519TestHolderProofVerifier implements HolderProofVerifier {

    private final PrivateKey privateKey;
    private final byte[] publicKey;

    private Ed25519TestHolderProofVerifier(PrivateKey privateKey, byte[] publicKey) {
        this.privateKey = privateKey;
        this.publicKey = publicKey.clone();
    }

    public static Ed25519TestHolderProofVerifier generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
            KeyPair pair = generator.generateKeyPair();
            return new Ed25519TestHolderProofVerifier(pair.getPrivate(), pair.getPublic().getEncoded());
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Ed25519 is unavailable", failure);
        }
    }

    public byte[] publicKey() {
        return publicKey.clone();
    }

    public byte[] sign(ProofCheck check) {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(privateKey);
            signature.update(message(check));
            return signature.sign();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Test proof could not be signed", failure);
        }
    }

    @Override
    public boolean verifies(ProofCheck check) {
        if (check == null || check.nonce() == null || check.proof() == null || check.verificationKey() == null) {
            return false;
        }
        if (!"Ed25519".equals(check.keyAlgorithm()) || !MessageDigest.isEqual(publicKey, check.verificationKey())) {
            return false;
        }
        byte[] actualNonce = sha256(check.nonce());
        if (check.nonceSha256() == null || !MessageDigest.isEqual(actualNonce, check.nonceSha256())) {
            return false;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("Ed25519");
            PublicKey key = factory.generatePublic(new X509EncodedKeySpec(check.verificationKey()));
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(message(check));
            return signature.verify(check.proof());
        } catch (GeneralSecurityException failure) {
            return false;
        }
    }

    private static byte[] message(ProofCheck check) {
        byte[] purpose = check.purpose() == null ? new byte[0] : check.purpose().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(2 + purpose.length + (16 * 4) + 8 + 4 + check.nonce().length);
        buffer.putShort((short) purpose.length);
        buffer.put(purpose);
        putUuid(buffer, check.challengeId());
        putUuid(buffer, check.organizationId());
        putUuid(buffer, check.membershipId());
        putUuid(buffer, check.credentialId());
        buffer.putLong(check.credentialEpoch());
        buffer.putInt(check.nonce().length);
        buffer.put(check.nonce());
        return buffer.array();
    }

    private static void putUuid(ByteBuffer buffer, UUID value) {
        if (value == null) {
            buffer.putLong(0);
            buffer.putLong(0);
            return;
        }
        buffer.putLong(value.getMostSignificantBits());
        buffer.putLong(value.getLeastSignificantBits());
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
