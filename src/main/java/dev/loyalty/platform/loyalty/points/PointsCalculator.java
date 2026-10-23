package dev.loyalty.platform.loyalty.points;

import java.math.BigInteger;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;

public final class PointsCalculator {

    private static final BigInteger KOPEKS_PER_POINT = BigInteger.valueOf(100);
    private static final BigInteger PERCENT_SCALE = BigInteger.valueOf(10_000);
    private static final BigInteger HALF_UP_BIAS = BigInteger.valueOf(5_000);

    private PointsCalculator() {
    }

    public static void checkRedemption(long pointsToRedeem, long grossKopeks, int maxRedemptionPercent) {
        BigInteger points = BigInteger.valueOf(pointsToRedeem);
        BigInteger gross = BigInteger.valueOf(grossKopeks);
        if (points.multiply(KOPEKS_PER_POINT).compareTo(gross) > 0
                || points.multiply(PERCENT_SCALE).compareTo(gross.multiply(BigInteger.valueOf(maxRedemptionPercent))) > 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        }
    }

    public static long cashKopeks(long grossKopeks, long pointsToRedeem) {
        return Math.subtractExact(grossKopeks, Math.multiplyExact(pointsToRedeem, 100));
    }

    public static long earnedPoints(long cashKopeks, int cashbackPercent) {
        if (cashKopeks < 0 || cashbackPercent < 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        BigInteger earned = BigInteger.valueOf(cashKopeks)
                .multiply(BigInteger.valueOf(cashbackPercent))
                .add(HALF_UP_BIAS)
                .divide(PERCENT_SCALE);
        try {
            return earned.longValueExact();
        } catch (ArithmeticException ex) {
            throw new LoyaltyFailure(LoyaltyErrorCode.OVERFLOW);
        }
    }
}
