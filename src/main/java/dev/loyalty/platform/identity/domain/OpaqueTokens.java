package dev.loyalty.platform.identity.domain;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

public final class OpaqueTokens {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private OpaqueTokens() {
    }

    public static String generate() {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        return ENCODER.encodeToString(raw);
    }

    public static Optional<byte[]> sha256(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            byte[] raw = DECODER.decode(token);
            if (raw.length != 32) {
                return Optional.empty();
            }
            return Optional.of(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (IllegalArgumentException | java.security.NoSuchAlgorithmException ex) {
            return Optional.empty();
        }
    }
}
