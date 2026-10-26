package dev.loyalty.platform.webcard;

import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "loyalty.channels")
public class LoyaltyChannelProperties {

    private final Web web = new Web();
    private final ExternalWallet externalWallet = new ExternalWallet();

    public Web getWeb() {
        return web;
    }

    public ExternalWallet getExternalWallet() {
        return externalWallet;
    }

    public static class Web {

        private boolean enabled;
        private final Subject subject = new Subject();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Subject getSubject() {
            return subject;
        }
    }

    public static class Subject {

        private UUID organizationId;
        private UUID membershipId;

        public UUID getOrganizationId() {
            return organizationId;
        }

        public void setOrganizationId(UUID organizationId) {
            this.organizationId = organizationId;
        }

        public UUID getMembershipId() {
            return membershipId;
        }

        public void setMembershipId(UUID membershipId) {
            this.membershipId = membershipId;
        }
    }

    public static class ExternalWallet {

        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
