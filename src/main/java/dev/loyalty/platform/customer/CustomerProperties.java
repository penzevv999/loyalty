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
    private final Qr qr = new Qr();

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

    public Qr getQr() {
        return qr;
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

    /**
     * Customer QR stays off until a pilot turns it on. TTL is enforced on the server.
     */
    public static class Qr {

        private boolean enabled;
        private Duration ttl = Duration.ofSeconds(60);
        private Duration refreshAfter = Duration.ofSeconds(45);
        private Duration minInterval = Duration.ofSeconds(5);
        private int maxPerWindow = 30;
        private Duration rateWindow = Duration.ofMinutes(15);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getTtl() {
            return ttl;
        }

        public void setTtl(Duration ttl) {
            this.ttl = ttl;
        }

        public Duration getRefreshAfter() {
            return refreshAfter;
        }

        public void setRefreshAfter(Duration refreshAfter) {
            this.refreshAfter = refreshAfter;
        }

        public Duration getMinInterval() {
            return minInterval;
        }

        public void setMinInterval(Duration minInterval) {
            this.minInterval = minInterval;
        }

        public int getMaxPerWindow() {
            return maxPerWindow;
        }

        public void setMaxPerWindow(int maxPerWindow) {
            this.maxPerWindow = maxPerWindow;
        }

        public Duration getRateWindow() {
            return rateWindow;
        }

        public void setRateWindow(Duration rateWindow) {
            this.rateWindow = rateWindow;
        }
    }
}
