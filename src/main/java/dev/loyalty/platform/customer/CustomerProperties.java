package dev.loyalty.platform.customer;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "loyalty.customer")
public class CustomerProperties {

    private Duration sessionTtl = Duration.ofHours(24);
    private Duration deviceIdleTtl = Duration.ofDays(90);
    private Duration deviceAbsoluteTtl = Duration.ofDays(180);
    private Duration refreshGrace = Duration.ofSeconds(5);
    private Duration recoveryWindow = Duration.ofMinutes(15);
    private int recoveryMaxFailures = 5;
    private boolean cookieSecure = true;
    private String phoneKey = "";
    private final Registration registration = new Registration();

    public Duration getSessionTtl() {
        return sessionTtl;
    }

    public void setSessionTtl(Duration sessionTtl) {
        this.sessionTtl = sessionTtl;
    }

    public Duration getDeviceIdleTtl() {
        return deviceIdleTtl;
    }

    public void setDeviceIdleTtl(Duration deviceIdleTtl) {
        this.deviceIdleTtl = deviceIdleTtl;
    }

    public Duration getDeviceAbsoluteTtl() {
        return deviceAbsoluteTtl;
    }

    public void setDeviceAbsoluteTtl(Duration deviceAbsoluteTtl) {
        this.deviceAbsoluteTtl = deviceAbsoluteTtl;
    }

    public Duration getRefreshGrace() {
        return refreshGrace;
    }

    public void setRefreshGrace(Duration refreshGrace) {
        this.refreshGrace = refreshGrace;
    }

    public Duration getRecoveryWindow() {
        return recoveryWindow;
    }

    public void setRecoveryWindow(Duration recoveryWindow) {
        this.recoveryWindow = recoveryWindow;
    }

    public int getRecoveryMaxFailures() {
        return recoveryMaxFailures;
    }

    public void setRecoveryMaxFailures(int recoveryMaxFailures) {
        this.recoveryMaxFailures = recoveryMaxFailures;
    }

    public boolean isCookieSecure() {
        return cookieSecure;
    }

    public void setCookieSecure(boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    public String getPhoneKey() {
        return phoneKey;
    }

    public void setPhoneKey(String phoneKey) {
        this.phoneKey = phoneKey;
    }

    public Registration getRegistration() {
        return registration;
    }

    public static class Registration {

        private boolean enabled;
        private final SmsOtp smsOtp = new SmsOtp();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public SmsOtp getSmsOtp() {
            return smsOtp;
        }
    }

    public static class SmsOtp {

        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
