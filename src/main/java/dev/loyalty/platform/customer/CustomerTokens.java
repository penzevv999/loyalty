package dev.loyalty.platform.customer;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

public final class CustomerTokens {

    public static final int SESSION_BYTES = 32;
    public static final int RECOVERY_BYTES = 16;

    private static final SecureRandom RANDOM = new SecureRandom();

    private CustomerTokens() {
    }

    public static String url(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    public static byte[] sha256(String token, int expectedBytes) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            byte[] raw = Base64.getUrlDecoder().decode(token.trim());
            if (raw.length != expectedBytes) {
                return null;
            }
            return MessageDigest.getInstance("SHA-256").digest(raw);
        } catch (IllegalArgumentException | java.security.NoSuchAlgorithmException ex) {
            return null;
        }
    }
}
