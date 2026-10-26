package dev.loyalty.platform.customer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;

class CustomerRegistrationRulesTest {

    @Test
    void phoneNormalizesToE164AndRejectsLocalOrShortNumbers() {
        assertThat(E164Phone.normalize(" +7 (999) 123-45-67 ")).contains("+79991234567");
        assertThat(E164Phone.normalize("89991234567")).isEmpty();
        assertThat(E164Phone.normalize("+0123456789")).isEmpty();
        assertThat(E164Phone.normalize("+123")).isEmpty();
        assertThat(E164Phone.normalize("<script>")).isEmpty();
    }

    @Test
    void idleExtensionNeverPassesTheAbsoluteLimit() {
        Instant issued = Instant.parse("2026-01-01T00:00:00Z");
        Instant absolute = CustomerAccessPolicy.absoluteExpiry(issued, Duration.ofDays(180));
        Instant nearEnd = absolute.minus(Duration.ofDays(1));
        assertThat(CustomerAccessPolicy.nextIdle(nearEnd, absolute, Duration.ofDays(90))).isEqualTo(absolute);
        assertThat(CustomerAccessPolicy.sessionExpiry(issued, Duration.ofHours(24)))
                .isEqualTo(issued.plus(Duration.ofHours(24)));
    }

    @Test
    void tokensCarryTheRequiredEntropyAndOnlyTheirHashIsComparable() {
        String session = CustomerTokens.url(CustomerTokens.SESSION_BYTES);
        String recovery = CustomerTokens.url(CustomerTokens.RECOVERY_BYTES);
        assertThat(Base64.getUrlDecoder().decode(session)).hasSize(32);
        assertThat(Base64.getUrlDecoder().decode(recovery)).hasSize(16);
        assertThat(CustomerTokens.sha256(session, 32)).hasSize(32);
        assertThat(CustomerTokens.sha256(recovery, 16)).hasSize(32);
        assertThat(CustomerTokens.sha256(session, 16)).isNull();
    }
}
