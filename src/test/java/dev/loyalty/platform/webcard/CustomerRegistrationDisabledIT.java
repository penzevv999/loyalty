package dev.loyalty.platform.webcard;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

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

@SpringBootTest(properties = "loyalty.customer.registration.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CustomerRegistrationDisabledIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void disabledRegistrationDoesNotOpenTheForm() throws Exception {
        WebCardSeed.Shop shop = new WebCardSeed(jdbc).shop(UUID.randomUUID(), UUID.randomUUID(), "Выключено");
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, 'disabled-enrollment-code-01')
                """, shop.organizationId());

        mvc.perform(get("/join/disabled-enrollment-code-01")).andExpect(status().isNotFound());
    }
}
