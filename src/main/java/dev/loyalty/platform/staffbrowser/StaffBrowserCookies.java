package dev.loyalty.platform.staffbrowser;

import java.time.Duration;
import java.time.Instant;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import dev.loyalty.platform.shared.DomainFailure;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Host-only session cookie. The value is the existing StaffSession secret.
 * It is never written into HTML, JavaScript storage, or the query string.
 */
@Component
public class StaffBrowserCookies {

    public static final String CREDENTIALS = "browser";

    private final StaffBrowserProperties properties;
    private final StaffIdentityService identity;
    private final java.time.Clock clock;

    public StaffBrowserCookies(StaffBrowserProperties properties, StaffIdentityService identity, java.time.Clock clock) {
        this.properties = properties;
        this.identity = identity;
        this.clock = clock;
    }

    public String sessionName() {
        return properties.isCookieSecure() ? "__Host-staff-session" : "staff-session";
    }

    public String read(HttpServletRequest request) {
        Cookie[] cookies = request == null ? null : request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (sessionName().equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    /**
     * Replaces any cookie presented before login so the caller cannot keep a pre-chosen session id.
     */
    public void supersede(HttpServletRequest request, HttpServletResponse response, StaffIdentityService.IssuedSession session) {
        String previous = read(request);
        if (previous != null && !previous.equals(session.accessToken())) {
            try {
                identity.logout(previous);
            } catch (DomainFailure ignored) {
                // An unknown planted cookie is not a live session.
            }
        }
        write(response, session.accessToken(), session.expiresAt());
    }

    public void write(HttpServletResponse response, String token, Instant expiresAt) {
        Duration age = Duration.between(clock.instant(), expiresAt);
        if (age.isNegative() || age.isZero()) {
            clear(response);
            return;
        }
        add(response, token, age);
    }

    public void clear(HttpServletResponse response) {
        add(response, "", Duration.ZERO);
    }

    private void add(HttpServletResponse response, String value, Duration age) {
        if (response == null) {
            return;
        }
        ResponseCookie cookie = ResponseCookie.from(sessionName(), value)
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .path("/")
                .sameSite("Lax")
                .maxAge(age)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
