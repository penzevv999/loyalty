package dev.loyalty.platform.identity.membercontext;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityTtlPolicyTest {

    @Test
    void lifetimesStayIndependentAndBounded() {
        SecurityTtlPolicy policy = new SecurityTtlPolicy(Duration.ofSeconds(40), Duration.ofSeconds(70));

        assertThat(policy.challengeLifetime()).isEqualTo(Duration.ofSeconds(40));
        assertThat(policy.contextLifetime()).isEqualTo(Duration.ofSeconds(70));
        assertThat(policy.challengeSeconds()).isEqualTo(40d);
        assertThat(policy.contextSeconds()).isEqualTo(70d);
    }

    @Test
    void zeroNegativeAndUnboundedLifetimesAreRejected() {
        assertThatThrownBy(() -> new SecurityTtlPolicy(Duration.ZERO, Duration.ofSeconds(40)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SecurityTtlPolicy(Duration.ofSeconds(-1), Duration.ofSeconds(40)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SecurityTtlPolicy(Duration.ofSeconds(40), SecurityTtlPolicy.MAXIMUM.plusMillis(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SecurityTtlPolicy(null, Duration.ofSeconds(40)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
