package dev.loyalty.platform.webcard;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "loyalty.channels.web.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class WebLoyaltyCardClosedSessionIT {

    static final UUID ORG = UUID.fromString("cccccccc-cccc-4ccc-8ccc-ccccccccccc1");
    static final UUID MEMBERSHIP = UUID.fromString("cccccccc-cccc-4ccc-8ccc-ccccccccccc2");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void copy(DynamicPropertyRegistry registry) {
        registry.add("loyalty.web-card.ui.messages.closed", () -> "закрыта <img src=x onerror=alert(1)>");
        registry.add("loyalty.channels.web.subject.organization-id", ORG::toString);
        registry.add("loyalty.channels.web.subject.membership-id", MEMBERSHIP::toString);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void enabledChannelWithoutCustomerSessionDoesNotRevealStoredBalances() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Закрытая витрина");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 54_321L);
        String version = jdbc.queryForObject("select version()", String.class);
        org.assertj.core.api.Assertions.assertThat(version).contains("PostgreSQL 17");

        mvc.perform(get("/card")
                        .param("organizationId", shop.organizationId().toString())
                        .param("membershipId", shop.membershipId().toString()))
                .andExpect(status().isForbidden())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("закрыта")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("data-phase=\"ready\""))))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("&lt;img src=x onerror=alert(1)&gt;")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("<img"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Закрытая витрина"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("54321"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("СекретноеИмяКлиента"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(shop.contactEmail()))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(shop.membershipId().toString()))));
    }
}
