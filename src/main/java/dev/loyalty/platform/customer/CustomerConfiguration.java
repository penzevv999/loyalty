package dev.loyalty.platform.customer;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({CustomerProperties.class, CustomerUiProperties.class})
public class CustomerConfiguration {

    @Bean
    PhoneSealer phoneSealer(CustomerProperties properties) {
        return new PhoneSealer(properties);
    }
}
