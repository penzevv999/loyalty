package dev.loyalty.platform.loyalty.points;

import java.math.BigInteger;
import java.util.Random;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PointsCalculatorTest {

    @Test
    void examplePurchaseEarnsTwentyPoints() {
        PointsCalculator.checkRedemption(100, 50_000, 50);
        assertThat(PointsCalculator.cashKopeks(50_000, 100)).isEqualTo(40_000);
        assertThat(PointsCalculator.earnedPoints(40_000, 5)).isEqualTo(20);
    }

    @Test
    void halfUpUsesIntegerArithmetic() {
        assertThat(PointsCalculator.earnedPoints(4_900, 1)).isZero();
        assertThat(PointsCalculator.earnedPoints(5_000, 1)).isEqualTo(1);
        assertThat(PointsCalculator.earnedPoints(0, 30)).isZero();
    }

    @Test
    void fullPointsPaymentHasNoCashback() {
        PointsCalculator.checkRedemption(100, 10_000, 100);
        assertThat(PointsCalculator.cashKopeks(10_000, 100)).isZero();
        assertThat(PointsCalculator.earnedPoints(0, 5)).isZero();
    }

    @Test
    void redemptionBoundsAndLongOverflowFailClosed() {
        assertThatCode(() -> PointsCalculator.checkRedemption(10, 100_000, 1)).doesNotThrowAnyException();
        assertThatThrownBy(() -> PointsCalculator.checkRedemption(11, 100_000, 1))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        assertThatThrownBy(() -> PointsCalculator.checkRedemption(251, 50_000, 50))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        assertThatThrownBy(() -> PointsCalculator.checkRedemption(Long.MAX_VALUE, Long.MAX_VALUE, 100))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        assertThat(PointsCalculator.earnedPoints(Long.MAX_VALUE, 30)).isPositive();
    }

    @Test
    void seededReferenceArithmeticCoversCashbackAndRedemptionBoundaries() {
        Random random = new Random(SEED);
        int combinations = 0;
        long[] cashSamples = {
                0L, 1L, 49L, 50L, 99L, 100L, 4_899L, 4_900L, 4_999L, 5_000L, 5_001L,
                40_000L, 9_000_000_000_000_000L, Long.MAX_VALUE
        };
        for (int percent = 1; percent <= 100; percent++) {
            for (long cash : cashSamples) {
                assertEarn(cash, percent);
                combinations++;
            }
        }
        long[] grossSamples = {100L, 10_001L, 50_000L, 100_000L, Long.MAX_VALUE / 100 * 100};
        int[] percents = {1, 5, 50, 100};
        for (int percent : percents) {
            for (long gross : grossSamples) {
                long onBoundary = maximumRedeemablePoints(gross, percent);
                assertThat(allows(onBoundary, gross, percent)).isTrue();
                assertThatCode(() -> PointsCalculator.checkRedemption(onBoundary, gross, percent))
                        .doesNotThrowAnyException();
                long cash = referenceCash(gross, onBoundary);
                assertThat(cash).isNotNegative();
                assertThat(PointsCalculator.cashKopeks(gross, onBoundary)).isEqualTo(cash);
                assertEarn(cash, percent);
                if (onBoundary < Long.MAX_VALUE && !allows(onBoundary + 1, gross, percent)) {
                    assertThatThrownBy(() -> PointsCalculator.checkRedemption(onBoundary + 1, gross, percent))
                            .isInstanceOf(LoyaltyFailure.class)
                            .extracting(error -> ((LoyaltyFailure) error).code())
                            .isEqualTo(LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
                }
                combinations++;
            }
        }
        for (int sample = 0; sample < 40; sample++) {
            int percent = 1 + random.nextInt(100);
            long gross = 100L + (random.nextLong() & 0x3FFF_FFFFL);
            long points = random.nextLong(maximumRedeemablePoints(gross, percent) + 1);
            long cash = referenceCash(gross, points);
            assertThat(PointsCalculator.cashKopeks(gross, points)).isEqualTo(cash);
            assertThat(cash).isNotNegative();
            assertEarn(cash, percent);
            assertThat(referenceEarn(cash, percent)).isLessThanOrEqualTo(referenceEarn(gross, percent));
            combinations++;
        }
        long settledCash = referenceCash(50_000L, 100L);
        assertThat(settledCash).isEqualTo(40_000L);
        assertThat(referenceEarn(settledCash, 5)).isEqualTo(20L);
        assertThat(referenceEarn(50_000L, 5)).isEqualTo(25L);
        assertThat(PointsCalculator.earnedPoints(settledCash, 5)).isEqualTo(20L);
        assertThatThrownBy(() -> PointsCalculator.earnedPoints(-1L, 5))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
        assertThatThrownBy(() -> PointsCalculator.cashKopeks(Long.MAX_VALUE, Long.MAX_VALUE / 100 + 1))
                .isInstanceOf(ArithmeticException.class);
        System.out.println("WP1 seed=" + SEED + " combinations=" + combinations
                + " halfUp4900=" + PointsCalculator.earnedPoints(4_900L, 1)
                + " halfUp5000=" + PointsCalculator.earnedPoints(5_000L, 1)
                + " maxCashAt100=" + PointsCalculator.earnedPoints(Long.MAX_VALUE, 100));
        assertThat(combinations).isEqualTo(1_460);
    }

    private static void assertEarn(long cashKopeks, int cashbackPercent) {
        assertThat(PointsCalculator.earnedPoints(cashKopeks, cashbackPercent))
                .isEqualTo(referenceEarn(cashKopeks, cashbackPercent));
    }

    private static long referenceCash(long grossKopeks, long pointsToRedeem) {
        return BigInteger.valueOf(grossKopeks)
                .subtract(BigInteger.valueOf(pointsToRedeem).multiply(BigInteger.valueOf(100)))
                .longValueExact();
    }

    private static long referenceEarn(long cashKopeks, int cashbackPercent) {
        return BigInteger.valueOf(cashKopeks)
                .multiply(BigInteger.valueOf(cashbackPercent))
                .add(BigInteger.valueOf(5_000))
                .divide(BigInteger.valueOf(10_000))
                .longValueExact();
    }

    private static boolean allows(long pointsToRedeem, long grossKopeks, int maxRedemptionPercent) {
        BigInteger points = BigInteger.valueOf(pointsToRedeem);
        BigInteger gross = BigInteger.valueOf(grossKopeks);
        return points.multiply(BigInteger.valueOf(100)).compareTo(gross) <= 0
                && points.multiply(BigInteger.valueOf(10_000))
                .compareTo(gross.multiply(BigInteger.valueOf(maxRedemptionPercent))) <= 0;
    }

    private static long maximumRedeemablePoints(long grossKopeks, int maxRedemptionPercent) {
        BigInteger gross = BigInteger.valueOf(grossKopeks);
        BigInteger byCash = gross.divide(BigInteger.valueOf(100));
        BigInteger byPercent = gross.multiply(BigInteger.valueOf(maxRedemptionPercent))
                .divide(BigInteger.valueOf(10_000));
        return byCash.min(byPercent).longValueExact();
    }

    private static final long SEED = 20261022L;
}
