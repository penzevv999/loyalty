package dev.loyalty.platform.customerqr;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

/**
 * Versioned opaque QR credential. The text is {@code lq1.} plus 256 bits from
 * {@link SecureRandom}. Callers persist only the SHA-256 of those 32 bytes.
 */
public final class QrPayload {

    public static final String PREFIX = "lq1.";
    public static final int SECRET_BYTES = 32;
    private static final int MAX_TEXT = 64;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private QrPayload() {
    }

    public record Parsed(byte[] hash, String text) {
    }

    public static Parsed issue() {
        byte[] secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        try {
            return new Parsed(sha256(secret), PREFIX + ENCODER.encodeToString(secret));
        } finally {
            java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    public static Optional<Parsed> parse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String text = raw.trim();
        if (text.length() < PREFIX.length() + 1 || text.length() > MAX_TEXT || !text.startsWith(PREFIX)) {
            return Optional.empty();
        }
        try {
            byte[] secret = DECODER.decode(text.substring(PREFIX.length()));
            if (secret.length != SECRET_BYTES) {
                return Optional.empty();
            }
            Parsed parsed = new Parsed(sha256(secret), text);
            java.util.Arrays.fill(secret, (byte) 0);
            return Optional.of(parsed);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static byte[] sha256(byte[] secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
