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

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class WebCardArbitrarySubjectIT {

    static final UUID ORG = UUID.fromString("dddddddd-dddd-4ddd-8ddd-ddddddddddd1");
    static final UUID MEMBERSHIP = UUID.fromString("dddddddd-dddd-4ddd-8ddd-ddddddddddd2");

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
    void localYamlMembershipThatIsNotTheFixtureStaysClosed() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Чужое членство");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 88_888L);
        long before = WebCardReads.loyaltyScans(jdbc);

        mvc.perform(get("/card"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-phase=\"ready\""))))
                .andExpect(content().string(not(containsString("Чужое членство"))))
                .andExpect(content().string(not(containsString("88888"))));

        assertThat(WebCardReads.loyaltyScans(jdbc)).isEqualTo(before);
    }
}
