package dev.loyalty.platform.organizations.domain;

import java.time.DateTimeException;
import java.time.ZoneId;

import dev.loyalty.platform.shared.DomainFailure;

public final class OrganizationRules {

    private OrganizationRules() {
    }

    public static String requireInn(String raw) {
        if (raw == null || !raw.matches("\\d{10}|\\d{12}") || !checksum(raw)) {
            throw DomainFailure.of(422, "INVALID_INN", "INN is invalid");
        }
        return raw;
    }

    public static String requireTimezone(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 100) {
            throw DomainFailure.of(422, "INVALID_TIMEZONE", "Timezone is invalid");
        }
        try {
            return ZoneId.of(raw.trim()).getId();
        } catch (DateTimeException ex) {
            throw DomainFailure.of(422, "INVALID_TIMEZONE", "Timezone is invalid");
        }
    }

    public static String requireText(String raw, int max) {
        if (raw == null) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > max) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        return trimmed;
    }

    private static boolean checksum(String inn) {
        int[] digits = inn.chars().map(character -> character - '0').toArray();
        if (digits.length == 10) {
            return checkDigit(digits, new int[] {2, 4, 10, 3, 5, 9, 4, 6, 8}) == digits[9];
        }
        return checkDigit(digits, new int[] {7, 2, 4, 10, 3, 5, 9, 4, 6, 8}) == digits[10]
                && checkDigit(digits, new int[] {3, 7, 2, 4, 10, 3, 5, 9, 4, 6, 8}) == digits[11];
    }

    private static int checkDigit(int[] digits, int[] coefficients) {
        int sum = 0;
        for (int i = 0; i < coefficients.length; i++) {
            sum += digits[i] * coefficients[i];
        }
        return (sum % 11) % 10;
    }
}
