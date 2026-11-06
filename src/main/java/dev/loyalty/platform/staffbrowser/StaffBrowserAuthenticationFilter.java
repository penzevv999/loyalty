package dev.loyalty.platform.staffbrowser;

import java.io.IOException;
import java.util.List;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.application.StaffPrincipalResolver;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.web.ApiErrorWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Cookie authentication for the browser workplace. CSRF is enforced by the security chain
 * before this filter. {@code POST /staff/qr/verify} is not matched here and stays bearer-only.
 *
 * <p>{@code GET /staff/qr} still accepts a bearer StaffSession so the existing scanner contract
 * keeps working when the browser flag is off. A bearer header never authorizes
 * {@code POST /staff/qr/scan}, workspace, or logout. Cookie authentication is marked
 * {@link StaffBrowserCookies#CREDENTIALS}; bearer authentication on the scanner page is not,
 * so the page can keep the bearer location list. The cookie value is not copied into the
 * security credentials.
 */
public class StaffBrowserAuthenticationFilter extends OncePerRequestFilter {

    private final StaffBrowserProperties properties;
    private final StaffBrowserService browser;
    private final StaffBrowserCookies cookies;
    private final StaffPrincipalResolver sessions;
    private final ApiErrorWriter errors;

    public StaffBrowserAuthenticationFilter(
            StaffBrowserProperties properties,
            StaffBrowserService browser,
            StaffBrowserCookies cookies,
            StaffPrincipalResolver sessions,
            ApiErrorWriter errors) {
        this.properties = properties;
        this.browser = browser;
        this.cookies = cookies;
        this.sessions = sessions;
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = path(request);
        if (closed(path)) {
            errors.write(request, response, 404, "BROWSER_DISABLED", "Staff browser is disabled");
            return;
        }
        if (isLogin(path)) {
            if (properties.isEnabled() && HttpMethod.GET.matches(request.getMethod())) {
                authenticateCookie(request, response, false);
            }
            try {
                filterChain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
            return;
        }
        boolean cookieAccepted = properties.isEnabled() || isScanner(path);
        if (cookieAccepted && properties.isEnabled()) {
            if (authenticateCookie(request, response, true)) {
                try {
                    filterChain.doFilter(request, response);
                } finally {
                    SecurityContextHolder.clearContext();
                }
                return;
            }
        } else if (cookies.read(request) != null && !properties.isEnabled()) {
            cookies.clear(response);
        }
        if (isScanner(path) && authenticateBearer(request)) {
            try {
                filterChain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean authenticateCookie(HttpServletRequest request, HttpServletResponse response, boolean requiredToClear) {
        String token = cookies.read(request);
        if (token == null) {
            return false;
        }
        java.util.Optional<StaffPrincipal> principal = browser.open(token);
        if (principal.isEmpty()) {
            if (requiredToClear) {
                cookies.clear(response);
            }
            return false;
        }
        setAuthentication(principal.get(), StaffBrowserCookies.CREDENTIALS);
        return true;
    }

    private boolean authenticateBearer(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        String token = header.substring("Bearer ".length()).trim();
        if (token.isEmpty()) {
            return false;
        }
        try {
            setAuthentication(sessions.requireBearer(token), "bearer");
            return true;
        } catch (DomainFailure ex) {
            return false;
        }
    }

    private static void setAuthentication(StaffPrincipal principal, Object credentials) {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, credentials, List.of());
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private boolean closed(String path) {
        return !properties.isEnabled()
                && (isLogin(path) || isWorkspace(path) || isLogout(path) || isScan(path) || isPurchase(path));
    }

    static boolean matches(HttpServletRequest request) {
        String path = path(request);
        return isLogin(path) || isLogout(path) || isWorkspace(path) || isScanner(path) || isScan(path) || isPurchase(path);
    }

    private static boolean isLogin(String path) {
        return "/staff/login".equals(path);
    }

    private static boolean isLogout(String path) {
        return "/staff/logout".equals(path);
    }

    private static boolean isWorkspace(String path) {
        return "/staff/workspace".equals(path) || path.startsWith("/staff/workspace/");
    }

    private static boolean isScanner(String path) {
        return "/staff/qr".equals(path);
    }

    private static boolean isScan(String path) {
        return "/staff/qr/scan".equals(path);
    }

    private static boolean isPurchase(String path) {
        return "/staff/purchases".equals(path) || path.startsWith("/staff/purchases/");
    }

    static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            return uri.substring(context.length());
        }
        return uri;
    }
}
