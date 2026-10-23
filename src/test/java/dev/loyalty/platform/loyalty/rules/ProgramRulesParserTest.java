package dev.loyalty.platform.loyalty.rules;

import java.util.stream.Stream;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class ProgramRulesParserTest {

    private final ProgramRulesParser parser = new ProgramRulesParser(JsonMapper.builder().build());

    @Test
    void parsesPointsBoundaries() {
        PointsRules low = (PointsRules) parser.parse("POINTS", points(1, 1, 1));
        PointsRules high = (PointsRules) parser.parse("POINTS", points(30, 100, 36500));

        assertThat(low.cashbackPercent()).isEqualTo(1);
        assertThat(low.maxRedemptionPercent()).isEqualTo(1);
        assertThat(low.pointsLifetimeDays()).isEqualTo(1);
        assertThat(high.cashbackPercent()).isEqualTo(30);
        assertThat(high.maxRedemptionPercent()).isEqualTo(100);
        assertThat(high.pointsLifetimeDays()).isEqualTo(36500);
    }

    @Test
    void parsesStampBoundaries() {
        StampRules low = (StampRules) parser.parse("STAMPS", stamps(1));
        StampRules high = (StampRules) parser.parse("STAMPS", stamps(100000));

        assertThat(low.threshold()).isEqualTo(1);
        assertThat(high.threshold()).isEqualTo(100000);
    }

    @ParameterizedTest
    @MethodSource("invalidRules")
    void rejectsMalformedRules(String programType, String json) {
        assertThatThrownBy(() -> parser.parse(programType, json))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_RULES);
    }

    @ParameterizedTest
    @MethodSource("integersOutsideLong")
    void rejectsIntegersOutsideLongAsInvalidRules(String programType, String json) {
        Throwable thrown = catchThrowable(() -> parser.parse(programType, json));

        assertThat(thrown).isInstanceOf(LoyaltyFailure.class);
        assertThat(((LoyaltyFailure) thrown).code()).isEqualTo(LoyaltyErrorCode.INVALID_RULES);
        assertThat(thrown).hasNoCause();
    }

    private static Stream<Arguments> integersOutsideLong() {
        String huge = "18446744073709551621";
        String tiny = "-9223372036854775809";
        return Stream.of(
                Arguments.of("POINTS", pointsField("rulesSchemaVersion", huge)),
                Arguments.of("POINTS", pointsField("rulesSchemaVersion", tiny)),
                Arguments.of("STAMPS", stampsField("rulesSchemaVersion", huge)),
                Arguments.of("STAMPS", stampsField("rulesSchemaVersion", tiny)),
                Arguments.of("POINTS", pointsField("cashbackPercent", huge)),
                Arguments.of("POINTS", pointsField("cashbackPercent", tiny)),
                Arguments.of("POINTS", pointsField("maxRedemptionPercent", huge)),
                Arguments.of("POINTS", pointsField("maxRedemptionPercent", tiny)),
                Arguments.of("POINTS", pointsField("pointsLifetimeDays", huge)),
                Arguments.of("POINTS", pointsField("pointsLifetimeDays", tiny)),
                Arguments.of("STAMPS", stampsField("threshold", huge)),
                Arguments.of("STAMPS", stampsField("threshold", tiny)));
    }

    private static String pointsField(String field, String literal) {
        String version = "rulesSchemaVersion".equals(field) ? literal : "1";
        String cashback = "cashbackPercent".equals(field) ? literal : "5";
        String redemption = "maxRedemptionPercent".equals(field) ? literal : "50";
        String lifetime = "pointsLifetimeDays".equals(field) ? literal : "180";
        return "{\"rulesSchemaVersion\":" + version
                + ",\"cashbackPercent\":" + cashback
                + ",\"maxRedemptionPercent\":" + redemption
                + ",\"pointsLifetimeDays\":" + lifetime + "}";
    }

    private static String stampsField(String field, String literal) {
        String version = "rulesSchemaVersion".equals(field) ? literal : "1";
        String threshold = "threshold".equals(field) ? literal : "5";
        return "{\"rulesSchemaVersion\":" + version + ",\"threshold\":" + threshold + "}";
    }

    private static Stream<Arguments> invalidRules() {
        return Stream.of(
                Arguments.of("POINTS", (String) null),
                Arguments.of("POINTS", ""),
                Arguments.of("POINTS", "[]"),
                Arguments.of("POINTS", "5"),
                Arguments.of("POINTS", "\"rules\""),
                Arguments.of("POINTS", "null"),
                Arguments.of("POINTS", "{}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":1}"),
                Arguments.of("POINTS", points(1, 1, 1).replace("}", ",\"extra\":1}")),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":2,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":0,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":1.0,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":\"1\",\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":null,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":true,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", points(0, 50, 180)),
                Arguments.of("POINTS", points(31, 50, 180)),
                Arguments.of("POINTS", points(5, 0, 180)),
                Arguments.of("POINTS", points(5, 101, 180)),
                Arguments.of("POINTS", points(5, 50, 0)),
                Arguments.of("POINTS", points(5, 50, 36501)),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5.5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", "{\"rulesSchemaVersion\":1,\"cashbackPercent\":\"5\",\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}"),
                Arguments.of("POINTS", stamps(5)),
                Arguments.of("STAMPS", points(5, 50, 180)),
                Arguments.of("STAMPS", stamps(0)),
                Arguments.of("STAMPS", stamps(100001)),
                Arguments.of("STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":5.5}"),
                Arguments.of("STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":\"5\"}"),
                Arguments.of("STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":null}"),
                Arguments.of("STAMPS", "{\"rulesSchemaVersion\":2,\"threshold\":5}"),
                Arguments.of("STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":5,\"extra\":true}"),
                Arguments.of("WALLET", points(5, 50, 180)),
                Arguments.of("POINTS", "{"));
    }

    private static String points(int cashback, int redemption, int lifetime) {
        return "{\"rulesSchemaVersion\":1,\"cashbackPercent\":" + cashback
                + ",\"maxRedemptionPercent\":" + redemption
                + ",\"pointsLifetimeDays\":" + lifetime + "}";
    }

    private static String stamps(int threshold) {
        return "{\"rulesSchemaVersion\":1,\"threshold\":" + threshold + "}";
    }
}
