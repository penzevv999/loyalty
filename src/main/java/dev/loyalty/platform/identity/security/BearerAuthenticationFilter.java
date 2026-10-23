package dev.loyalty.platform.identity.security;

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
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class BearerAuthenticationFilter extends OncePerRequestFilter {

    private final StaffPrincipalResolver sessions;
    private final ApiErrorWriter errors;

    public BearerAuthenticationFilter(StaffPrincipalResolver sessions, ApiErrorWriter errors) {
        this.sessions = sessions;
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (isPublic(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        String token = bearer(request);
        if (token == null) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            StaffPrincipal principal = isLogout(request)
                    ? sessions.findForLogout(token).orElseThrow(() -> DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required"))
                    : sessions.requireBearer(token);
            UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(principal, token, List.of());
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } catch (DomainFailure failure) {
            errors.write(request, response, 401, "UNAUTHENTICATED", "Authentication is required");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static boolean isPublic(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")) {
            return true;
        }
        return HttpMethod.POST.matches(request.getMethod())
                && (path.equals("/v1/staff/accounts") || path.equals("/v1/staff/sessions"));
    }

    private static boolean isLogout(HttpServletRequest request) {
        return HttpMethod.DELETE.matches(request.getMethod()) && "/v1/staff/sessions/current".equals(request.getRequestURI());
    }

    private static String bearer(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        String token = header.substring("Bearer ".length()).trim();
        return token.isEmpty() ? null : token;
    }
}
