package dev.loyalty.platform.webcard;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.customer.CustomerSessionService;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableConfigurationProperties({LoyaltyChannelProperties.class, WebCardUiProperties.class})
public class WebCardConfiguration {

    @Bean
    CustomerCardAccess customerCardAccess(
            Environment environment,
            LoyaltyChannelProperties channels,
            JdbcTemplate jdbc,
            CustomerSessionService sessions,
            CustomerCookies cookies) {
        CustomerCardAccess fallback = environment.matchesProfiles("local")
                ? new LocalDemoCardAccess(environment, channels, jdbc)
                : new ConfiguredCustomerCardAccess();
        return new SessionThenDemoCardAccess(sessions, cookies, fallback);
    }

    @Bean
    MemberCardReader memberCardReader(
            PlatformTransactionManager transactions, JdbcClient jdbc, ObjectMapper json, WebCardUiProperties copy) {
        return new JdbcMemberCardReader(transactions, jdbc, json, copy);
    }
}
