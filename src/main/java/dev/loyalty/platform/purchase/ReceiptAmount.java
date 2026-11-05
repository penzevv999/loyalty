package dev.loyalty.platform.purchase;

import java.math.BigDecimal;

import dev.loyalty.platform.shared.DomainFailure;

/**
 * Rubles written by the barista, stored as integer kopeks.
 * Float and double are not accepted.
 */
public final class ReceiptAmount {

    private ReceiptAmount() {
    }

    public static long kopeks(String text) {
        if (text == null || !text.matches("[0-9]{1,12}(\\.[0-9]{1,2})?")) {
            throw invalid();
        }
        BigDecimal rubles = new BigDecimal(text);
        if (rubles.signum() <= 0) {
            throw invalid();
        }
        try {
            return rubles.movePointRight(2).longValueExact();
        } catch (ArithmeticException ex) {
            throw invalid();
        }
    }

    public static String rubles(long kopeks) {
        if (kopeks <= 0) {
            throw invalid();
        }
        long rubles = kopeks / 100;
        int fraction = (int) (kopeks % 100);
        return rubles + "." + (fraction < 10 ? "0" : "") + fraction;
    }

    private static DomainFailure invalid() {
        return DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
    }
}
