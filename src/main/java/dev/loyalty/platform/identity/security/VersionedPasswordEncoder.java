package dev.loyalty.platform.identity.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * BCrypt cost 12 over a SHA-256 digest, so passwords longer than 72 bytes stay distinct.
 * Stored form is {@code {bcrypt-sha256-v1}} plus the BCrypt hash. Legacy raw BCrypt hashes still match.
 */
public final class VersionedPasswordEncoder implements PasswordEncoder {

    public static final String PREFIX = "{bcrypt-sha256-v1}";

    private final BCryptPasswordEncoder bcrypt;

    public VersionedPasswordEncoder() {
        this(new BCryptPasswordEncoder(12));
    }

    VersionedPasswordEncoder(BCryptPasswordEncoder bcrypt) {
        this.bcrypt = bcrypt;
    }

    @Override
    public String encode(CharSequence rawPassword) {
        return PREFIX + bcrypt.encode(digest(rawPassword));
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (rawPassword == null || encodedPassword == null || encodedPassword.isBlank()) {
            return false;
        }
        try {
            if (encodedPassword.startsWith(PREFIX)) {
                return bcrypt.matches(digest(rawPassword), encodedPassword.substring(PREFIX.length()));
            }
            if (encodedPassword.startsWith("$2a$") || encodedPassword.startsWith("$2b$") || encodedPassword.startsWith("$2y$")) {
                return bcrypt.matches(rawPassword, encodedPassword);
            }
            return false;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String digest(CharSequence rawPassword) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest(rawPassword.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }
}
