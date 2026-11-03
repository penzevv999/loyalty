package dev.loyalty.platform.staffbrowser;

import dev.loyalty.platform.identity.application.StaffPrincipalResolver;
import dev.loyalty.platform.web.ApiErrorWriter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.session.NullAuthenticatedSessionStrategy;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

/**
 * Browser staff routes only. Bearer {@code POST /staff/qr/verify} stays on the stateless staff chain,
 * where CSRF is intentionally absent because the browser does not attach that credential.
 *
 * <p>The CSRF cookie is not rotated when this chain sets the staff authentication. The scanner page
 * posts several times with the token rendered into that page. SameSite=Lax still blocks a cross-site
 * post from carrying the staff cookie. Login itself still requires the token from the login form.
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class StaffBrowserSecurityConfiguration {

    @Bean
    StaffBrowserAuthenticationFilter staffBrowserAuthenticationFilter(
            StaffBrowserProperties properties,
            StaffBrowserService browser,
            StaffBrowserCookies cookies,
            StaffPrincipalResolver sessions,
            ApiErrorWriter errors) {
        return new StaffBrowserAuthenticationFilter(properties, browser, cookies, sessions, errors);
    }

    @Bean
    FilterRegistrationBean<StaffBrowserAuthenticationFilter> staffBrowserAuthenticationRegistration(
            StaffBrowserAuthenticationFilter filter) {
        FilterRegistrationBean<StaffBrowserAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @Order(0)
    SecurityFilterChain staffBrowserSecurity(
            HttpSecurity http,
            StaffBrowserProperties properties,
            StaffBrowserAuthenticationFilter browser,
            ApiErrorWriter errors) throws Exception {
        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieName("staff-csrf");
        csrf.setHeaderName("X-CSRF-TOKEN");
        csrf.setCookiePath("/");
        csrf.setCookieCustomizer(cookie -> cookie.secure(properties.isCookieSecure()).sameSite("Lax").httpOnly(true).path("/"));
        CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
        requestHandler.setCsrfRequestAttributeName(null);
        http.securityMatcher(StaffBrowserAuthenticationFilter::matches)
                .csrf(csrfConfig -> csrfConfig
                        .csrfTokenRepository(csrf)
                        .csrfTokenRequestHandler(requestHandler)
                        .sessionAuthenticationStrategy(new NullAuthenticatedSessionStrategy()))
                .cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/staff/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/staff/login").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, exception) -> {
                            if (workspaceDocument(request)) {
                                response.setHeader("Cache-Control", "no-store");
                                response.sendRedirect("/staff/login");
                                return;
                            }
                            errors.write(request, response, 401, "UNAUTHENTICATED", "Authentication is required");
                        })
                        .accessDeniedHandler((request, response, exception) ->
                                errors.write(request, response, 403, "ACCESS_DENIED", "Access denied")))
                .addFilterBefore(browser, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static boolean workspaceDocument(jakarta.servlet.http.HttpServletRequest request) {
        if (!HttpMethod.GET.matches(request.getMethod())) {
            return false;
        }
        String path = StaffBrowserAuthenticationFilter.path(request);
        if (!"/staff/workspace".equals(path) && !path.startsWith("/staff/workspace/")) {
            return false;
        }
        String accept = request.getHeader("Accept");
        return accept == null || accept.contains("text/html") || accept.contains("*/*");
    }
}
