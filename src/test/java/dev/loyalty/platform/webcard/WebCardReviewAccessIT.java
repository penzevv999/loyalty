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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "loyalty.channels.web.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("review")
@Testcontainers
class WebCardReviewAccessIT {

    static final UUID ORG = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeee1");
    static final UUID MEMBERSHIP = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeee2");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void subject(DynamicPropertyRegistry registry) {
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
    void reviewProfileDoesNotOpenAConfiguredSubjectOrReadLoyalty() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Обзорная витрина");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 54_321L);
        long before = WebCardReads.loyaltyScans(jdbc);

        mvc.perform(get("/card")
                        .param("organizationId", ORG.toString())
                        .param("membershipId", MEMBERSHIP.toString()))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-phase=\"ready\""))))
                .andExpect(content().string(not(containsString("Обзорная витрина"))))
                .andExpect(content().string(not(containsString("54321"))))
                .andExpect(content().string(containsString("закрыта")));

        assertThat(WebCardReads.loyaltyScans(jdbc)).isEqualTo(before);
    }
}
