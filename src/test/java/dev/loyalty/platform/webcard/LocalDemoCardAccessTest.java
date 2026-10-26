package dev.loyalty.platform.webcard;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class LocalDemoCardAccessTest {

    @Test
    void demoModeRequiresLocalLoopbackAndTheCanonicalSubject() {
        assertThat(LocalDemoCardAccess.demoConfigured(environment("local"), canonicalChannels())).isTrue();
    }

    @Test
    void reviewTestProdAndPublicBindStayClosed() {
        LoyaltyChannelProperties channels = canonicalChannels();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("review"), channels)).isFalse();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("test"), channels)).isFalse();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("prod"), channels)).isFalse();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("local", "review"), channels)).isFalse();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("local", "test"), channels)).isFalse();
        assertThat(LocalDemoCardAccess.demoConfigured(environment("local", "prod"), channels)).isFalse();

        MockEnvironment published = environment("local");
        published.setProperty("server.address", "0.0.0.0");
        assertThat(LocalDemoCardAccess.demoConfigured(published, channels)).isFalse();
    }

    @Test
    void arbitraryYamlMembershipIsNotADemoSubject() {
        LoyaltyChannelProperties channels = canonicalChannels();
        channels.getWeb().getSubject().setMembershipId(java.util.UUID.randomUUID());
        assertThat(LocalDemoCardAccess.demoConfigured(environment("local"), channels)).isFalse();
    }

    private static MockEnvironment environment(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        environment.setProperty("server.address", "127.0.0.1");
        return environment;
    }

    private static LoyaltyChannelProperties canonicalChannels() {
        LoyaltyChannelProperties channels = new LoyaltyChannelProperties();
        channels.getWeb().setEnabled(true);
        channels.getWeb().getSubject().setOrganizationId(LocalDemoFixture.ORGANIZATION_ID);
        channels.getWeb().getSubject().setMembershipId(LocalDemoFixture.MEMBERSHIP_ID);
        return channels;
    }
}
