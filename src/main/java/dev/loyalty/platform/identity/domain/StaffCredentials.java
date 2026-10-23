package dev.loyalty.platform.identity.domain;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

import dev.loyalty.platform.shared.DomainFailure;

public final class StaffCredentials {

    public static final int PASSWORD_MIN_CODE_POINTS = 12;
    public static final int PASSWORD_MAX_CODE_POINTS = 128;
    public static final int LOGIN_PASSWORD_MAX_UTF8_BYTES = 4096;

    private static final Pattern USERNAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{2,63}$");

    private StaffCredentials() {
    }

    public static String normalizeUsername(String raw) {
        if (raw == null) {
            throw validation();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!USERNAME.matcher(normalized).matches()) {
            throw validation();
        }
        return normalized;
    }

    public static void requireNewPassword(String password) {
        int codePoints = passwordCodePoints(password);
        if (codePoints < PASSWORD_MIN_CODE_POINTS || codePoints > PASSWORD_MAX_CODE_POINTS) {
            throw validation();
        }
    }

    public static void requirePresentedPassword(String password) {
        if (!isAcceptableLoginPassword(password)) {
            throw validation();
        }
    }

    public static boolean isAcceptableLoginPassword(String password) {
        if (password == null || password.isEmpty() || containsUnpairedSurrogate(password)) {
            return false;
        }
        return password.getBytes(StandardCharsets.UTF_8).length <= LOGIN_PASSWORD_MAX_UTF8_BYTES;
    }

    /**
     * Unicode code points in {@code password}, or {@code -1} when the string is absent or contains an unpaired surrogate.
     * Length is not measured in UTF-16 code units and the secret is not normalized.
     */
    public static int passwordCodePoints(String password) {
        if (password == null || containsUnpairedSurrogate(password)) {
            return -1;
        }
        return password.codePointCount(0, password.length());
    }

    public static boolean containsUnpairedSurrogate(String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    return true;
                }
                index++;
            } else if (Character.isLowSurrogate(current)) {
                return true;
            }
        }
        return false;
    }

    private static DomainFailure validation() {
        return DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
    }
}
