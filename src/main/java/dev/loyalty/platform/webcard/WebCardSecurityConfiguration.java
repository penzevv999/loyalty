package dev.loyalty.platform.webcard;

import dev.loyalty.platform.customer.CustomerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebCardSecurityConfiguration {

    /**
     * Customer pages answer without a staff session. A configured membership is not authentication.
     * State-changing customer posts require the CSRF cookie issued with the form.
     */
    @Bean
    @Order(-1)
    SecurityFilterChain webCardSecurity(HttpSecurity http, CustomerProperties customers) throws Exception {
        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieName("customer-csrf");
        csrf.setCookiePath("/");
        csrf.setCookieCustomizer(cookie -> cookie.secure(customers.isCookieSecure()).sameSite("Lax").httpOnly(true).path("/"));
        CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
        requestHandler.setCsrfRequestAttributeName(null);
        http.securityMatcher(
                        "/card",
                        "/card/qr",
                        "/join/**",
                        "/recover",
                        "/session/**",
                        "/manifest.webmanifest",
                        "/sw.js",
                        "/assets/**",
                        "/icons/**")
                .csrf(csrfConfig -> csrfConfig.csrfTokenRepository(csrf).csrfTokenRequestHandler(requestHandler))
                .cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
