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
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"local", "review"})
@Testcontainers
class WebCardLocalReviewAccessIT {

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
    void localCombinedWithReviewStaysClosed() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Смешанный профиль");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 12_121L);
        long before = WebCardReads.loyaltyScans(jdbc);

        mvc.perform(get("/card").param("membershipId", shop.membershipId().toString()))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(org.hamcrest.Matchers.containsString("data-phase=\"ready\""))))
                .andExpect(content().string(not(org.hamcrest.Matchers.containsString("12121"))))
                .andExpect(content().string(not(org.hamcrest.Matchers.containsString("Смешанный профиль"))));

        assertThat(WebCardReads.loyaltyScans(jdbc)).isEqualTo(before);
    }
}
