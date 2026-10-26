package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import dev.loyalty.platform.customer.CustomerRegistrationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "loyalty.customer.registration.enabled=true",
        "loyalty.customer.registration.sms-otp.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CustomerOtpBlockedIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CustomerRegistrationService registration;

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void otpFlagWithoutAVerifierDoesNotCreateACustomer() {
        WebCardSeed.Shop shop = new WebCardSeed(jdbc).shop(UUID.randomUUID(), UUID.randomUUID(), "ОТП");
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, 'otp-enrollment-code-00001')
                """, shop.organizationId());
        int before = jdbc.queryForObject("select count(*) from customers.customer", Integer.class);

        assertThat(registration.register("otp-enrollment-code-00001", "+79991234567", true).kind())
                .isEqualTo(CustomerRegistrationService.RegistrationResult.Kind.OTP);
        assertThat(jdbc.queryForObject("select count(*) from customers.customer", Integer.class)).isEqualTo(before);
    }
}
