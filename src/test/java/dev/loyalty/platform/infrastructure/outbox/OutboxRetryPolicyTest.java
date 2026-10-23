package dev.loyalty.platform.infrastructure.outbox;

import java.time.Duration;

import dev.loyalty.platform.infrastructure.outbox.config.OutboxDispatchProperties;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxRetryPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxRetryPolicyTest {

    @Test
    void backoffIsFiveTenTwentyThenCappedWithoutOverflow() {
        Duration base = Duration.ofSeconds(5);
        Duration cap = Duration.ofMinutes(15);
        assertThat(OutboxRetryPolicy.delay(1, base, cap)).isEqualTo(Duration.ofSeconds(5));
        assertThat(OutboxRetryPolicy.delay(2, base, cap)).isEqualTo(Duration.ofSeconds(10));
        assertThat(OutboxRetryPolicy.delay(3, base, cap)).isEqualTo(Duration.ofSeconds(20));
        assertThat(OutboxRetryPolicy.delay(12, base, cap)).isEqualTo(cap);
        assertThat(OutboxRetryPolicy.delay(40, base, cap)).isEqualTo(cap);
    }

    @Test
    void productionRejectsLeaseShorterThanFiveSeconds() {
        OutboxDispatchProperties properties = new OutboxDispatchProperties();
        properties.setLeaseDuration(Duration.ofSeconds(1));
        properties.setTransportTimeout(Duration.ofMillis(200));
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        assertThatThrownBy(() -> properties.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lease-duration");
    }
}
