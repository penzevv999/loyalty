package dev.loyalty.platform.customerqr;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(StaffScannerProperties.class)
public class CustomerQrConfiguration {
}
