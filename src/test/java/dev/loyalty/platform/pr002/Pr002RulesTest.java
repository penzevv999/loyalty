package dev.loyalty.platform.pr002;

import java.nio.charset.StandardCharsets;

import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.identity.domain.TotpCodes;
import dev.loyalty.platform.organizations.domain.OrganizationRules;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Pr002RulesTest {

    @Test
    void totpMatchesRfc6238VectorAndInnChecksumRejectsABadDigit() {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        assertThat(TotpCodes.code(secret, 1)).isEqualTo("287082");
        assertThat(OrganizationRules.requireInn("7707083893")).isEqualTo("7707083893");
        assertThat(OrganizationRules.requireInn("500100732259")).isEqualTo("500100732259");
        assertThatThrownBy(() -> OrganizationRules.requireInn("7707083894"))
                .hasMessageContaining("INN");
        assertThat(OrganizationRules.requireTimezone("Europe/Moscow")).isEqualTo("Europe/Moscow");
    }

    @Test
    void passwordLengthCountsUnicodeCodePointsAndRejectsUnpairedSurrogates() {
        assertThat(StaffCredentials.passwordCodePoints("😀".repeat(6))).isEqualTo(6);
        assertThat(StaffCredentials.passwordCodePoints("😀".repeat(12))).isEqualTo(12);
        assertThat(StaffCredentials.passwordCodePoints("😀".repeat(128))).isEqualTo(128);
        assertThatThrownBy(() -> StaffCredentials.requireNewPassword("😀".repeat(6))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> StaffCredentials.requireNewPassword("😀".repeat(11))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> StaffCredentials.requireNewPassword("😀".repeat(129))).isInstanceOf(RuntimeException.class);
        StaffCredentials.requireNewPassword("😀".repeat(12));
        StaffCredentials.requireNewPassword("😀".repeat(65));
        StaffCredentials.requireNewPassword("😀".repeat(128));
        StaffCredentials.requireNewPassword("a".repeat(12));
        StaffCredentials.requireNewPassword("a".repeat(128));
        StaffCredentials.requireNewPassword("я".repeat(37));
        StaffCredentials.requireNewPassword("Abcдеж" + "😀".repeat(8));
        String unpaired = "01234567890" + "\uD800";
        assertThat(StaffCredentials.containsUnpairedSurrogate(unpaired)).isTrue();
        assertThat(StaffCredentials.passwordCodePoints(unpaired)).isEqualTo(-1);
        assertThatThrownBy(() -> StaffCredentials.requireNewPassword(unpaired)).isInstanceOf(RuntimeException.class);
        StaffCredentials.requirePresentedPassword("😀".repeat(6));
        assertThat(StaffCredentials.isAcceptableLoginPassword("")).isFalse();
        assertThat(StaffCredentials.isAcceptableLoginPassword("a".repeat(4097))).isFalse();
        assertThatThrownBy(() -> StaffCredentials.requirePresentedPassword(unpaired)).isInstanceOf(RuntimeException.class);
    }
}
