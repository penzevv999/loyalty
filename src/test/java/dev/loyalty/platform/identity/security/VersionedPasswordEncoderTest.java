package dev.loyalty.platform.identity.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class VersionedPasswordEncoderTest {

    private final VersionedPasswordEncoder encoder = new VersionedPasswordEncoder();

    @Test
    void digestKeepsPasswordsDistinctPastTheBcryptByteLimit() {
        String shared = "a".repeat(72);
        String left = shared + "LEFT-tail";
        String right = shared + "RIGHT-tail";
        String encoded = encoder.encode(left);

        assertThat(encoded).startsWith(VersionedPasswordEncoder.PREFIX + "$2");
        assertThat(encoded).doesNotContain(left);
        assertThat(encoder.matches(left, encoded)).isTrue();
        assertThat(encoder.matches(right, encoded)).isFalse();
        assertThat(encoder.matches(shared, encoded)).isFalse();
        assertThat(encoder.matches("я".repeat(36), encoder.encode("я".repeat(36)))).isTrue();
        assertThat(encoder.matches("я".repeat(37), encoder.encode("я".repeat(36)))).isFalse();
    }

    @Test
    void legacyBcryptHashStillMatchesAndOverlongInputDoesNotThrow() {
        String password = "legacy-password-ok";
        String legacy = new BCryptPasswordEncoder(12).encode(password);

        assertThat(legacy).startsWith("$2");
        assertThat(encoder.matches(password, legacy)).isTrue();
        assertThat(encoder.matches("legacy-password-no", legacy)).isFalse();
        assertThat(encoder.matches("b".repeat(80), legacy)).isFalse();
    }
}
