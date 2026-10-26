package dev.loyalty.platform.webcard;

import java.util.Optional;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.customer.CustomerSessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

final class SessionThenDemoCardAccess implements CustomerCardAccess {

    private final CustomerSessionService sessions;
    private final CustomerCookies cookies;
    private final CustomerCardAccess fallback;

    SessionThenDemoCardAccess(CustomerSessionService sessions, CustomerCookies cookies, CustomerCardAccess fallback) {
        this.sessions = sessions;
        this.cookies = cookies;
        this.fallback = fallback;
    }

    @Override
    public Optional<CustomerCardSubject> current() {
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return fallback.current();
        }
        HttpServletRequest request = attributes.getRequest();
        String session = CustomerCookies.read(request, cookies.sessionName());
        String device = CustomerCookies.read(request, cookies.deviceName());
        if (session == null && device == null) {
            return fallback.current();
        }
        boolean refresh = "GET".equalsIgnoreCase(request.getMethod()) && CustomerCookies.topLevelNavigation(request);
        CustomerSessionService.OpenResult result = sessions.open(session, device, refresh);
        HttpServletResponse response = attributes.getResponse();
        if (result.sessionToken() != null) {
            cookies.write(response, result.sessionToken(), result.deviceToken(), result.deviceExpiresAt());
        }
        if (result.kind() == CustomerSessionService.OpenResult.Kind.CONTINUE) {
            request.setAttribute(CustomerCookies.CONTINUE, Boolean.TRUE);
        }
        if (result.kind() != CustomerSessionService.OpenResult.Kind.OPEN || result.subject() == null) {
            return Optional.empty();
        }
        return Optional.of(new CustomerCardSubject(result.subject().organizationId(), result.subject().membershipId()));
    }
}
