package dev.loyalty.platform.customer;

import java.time.Duration;
import java.time.Instant;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class CustomerCookies {

    public static final String CONTINUE = "customer.continue";

    private final CustomerProperties properties;
    private final java.time.Clock clock;

    public CustomerCookies(CustomerProperties properties, java.time.Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public String sessionName() {
        return properties.isCookieSecure() ? "__Host-customer-session" : "customer-session";
    }

    public String deviceName() {
        return properties.isCookieSecure() ? "__Host-customer-device" : "customer-device";
    }

    public static String read(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public static boolean topLevelNavigation(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        String destination = request.getHeader("Sec-Fetch-Dest");
        String mode = request.getHeader("Sec-Fetch-Mode");
        boolean siteAllowed = "none".equals(site) || "same-origin".equals(site);
        boolean document = destination == null || "document".equals(destination);
        boolean navigate = mode == null || "navigate".equals(mode);
        return siteAllowed && document && navigate;
    }

    public void write(HttpServletResponse response, String sessionToken, String deviceToken, Instant deviceExpiresAt) {
        if (response == null) {
            return;
        }
        if (sessionToken != null) {
            add(response, sessionName(), sessionToken, properties.getSessionTtl());
        }
        if (deviceToken != null && deviceExpiresAt != null) {
            Duration age = Duration.between(clock.instant(), deviceExpiresAt);
            if (!age.isZero() && !age.isNegative()) {
                add(response, deviceName(), deviceToken, age);
            }
        }
    }

    public void clear(HttpServletResponse response) {
        if (response == null) {
            return;
        }
        add(response, sessionName(), "", Duration.ZERO);
        add(response, deviceName(), "", Duration.ZERO);
    }

    private void add(HttpServletResponse response, String name, String value, Duration age) {
        ResponseCookie cookie = ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .path("/")
                .sameSite("Lax")
                .maxAge(age)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
