package dev.loyalty.platform.purchase;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ManualPurchaseProperties.class)
public class PurchaseConfiguration {
}
