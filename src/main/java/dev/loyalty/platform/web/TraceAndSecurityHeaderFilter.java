package dev.loyalty.platform.web;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceAndSecurityHeaderFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        request.setAttribute(ApiErrorWriter.TRACE_ID, UUID.randomUUID().toString());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", contentSecurityPolicy(request));
        response.setHeader("X-Permitted-Cross-Domain-Policies", "none");
        if (personal(request.getRequestURI())) {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("Pragma", "no-cache");
        }
        if (request.getRequestURI().startsWith("/v1/")) {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("Pragma", "no-cache");
        }
        filterChain.doFilter(request, response);
    }

    private static String contentSecurityPolicy(HttpServletRequest request) {
        if ("/sw.js".equals(request.getRequestURI())) {
            return "default-src 'none'; script-src 'self'; connect-src 'self'";
        }
        if (customerPage(request.getRequestURI())) {
            return "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' blob:; script-src 'self'; "
                    + "connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'self'";
        }
        if (request.getRequestURI().startsWith("/staff/qr")) {
            return "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' blob:; script-src 'self'; "
                    + "connect-src 'self'; base-uri 'none'; form-action 'self'";
        }
        return "default-src 'none'";
    }

    private static boolean customerPage(String uri) {
        return "/card".equals(uri) || "/card/qr".equals(uri) || "/recover".equals(uri)
                || uri.startsWith("/join/") || uri.startsWith("/session/");
    }

    private static boolean personal(String uri) {
        return customerPage(uri) || uri.startsWith("/staff/qr");
    }
}
