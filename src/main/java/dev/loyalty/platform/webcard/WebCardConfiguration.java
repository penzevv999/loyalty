package dev.loyalty.platform.webcard;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableConfigurationProperties({LoyaltyChannelProperties.class, WebCardUiProperties.class})
public class WebCardConfiguration {

    @Bean
    @Profile("local")
    CustomerCardAccess localDemoCardAccess(
            Environment environment, LoyaltyChannelProperties channels, JdbcTemplate jdbc) {
        return new LocalDemoCardAccess(environment, channels, jdbc);
    }

    @Bean
    @Profile("!local")
    CustomerCardAccess configuredCustomerCardAccess() {
        return new ConfiguredCustomerCardAccess();
    }

    @Bean
    MemberCardReader memberCardReader(
            PlatformTransactionManager transactions, JdbcClient jdbc, ObjectMapper json, WebCardUiProperties copy) {
        return new JdbcMemberCardReader(transactions, jdbc, json, copy);
    }
}
