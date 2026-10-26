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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class WebCardLocalFixtureAccessIT {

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
    void confirmedSyntheticFixtureOpensAndIgnoresQueryIds() throws Exception {
        assertThat(jdbc.queryForObject("select version()", String.class)).contains("PostgreSQL 17");
        new WebCardSeed(jdbc).clear();
        LocalDemoFixture.insertIfAbsent(jdbc);
        WebCardSeed.Shop other = new WebCardSeed(jdbc).shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая обжарка");
        new WebCardSeed(jdbc).account(other, "POINTS", 99_991L);

        mvc.perform(get("/card").param("membershipId", other.membershipId().toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"ready\"")))
                .andExpect(content().string(containsString("Северная чашка")))
                .andExpect(content().string(containsString("06 / 08")))
                .andExpect(content().string(not(containsString("Чужая обжарка"))))
                .andExpect(content().string(not(containsString("99991"))))
                .andExpect(content().string(not(containsString(LocalDemoFixture.CONTACT_EMAIL))))
                .andExpect(content().string(not(containsString(other.membershipId().toString()))));
    }

    @Test
    void missingSyntheticFixtureDoesNotReadLoyaltyOrOpenTheCard() throws Exception {
        new WebCardSeed(jdbc).clear();
        long before = WebCardReads.loyaltyScans(jdbc);

        mvc.perform(get("/card"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("закрыта")))
                .andExpect(content().string(not(containsString("data-phase=\"ready\""))));

        assertThat(WebCardReads.loyaltyScans(jdbc)).isEqualTo(before);
    }

    @Test
    void canonicalIdsWithoutTheFixtureMarkerStayClosed() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        seed.clear();
        WebCardSeed.Shop shop = seed.shop(
                LocalDemoFixture.ORGANIZATION_ID, LocalDemoFixture.MEMBERSHIP_ID, "Реальная сеть");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 77_777L);
        long before = WebCardReads.loyaltyScans(jdbc);

        mvc.perform(get("/card").param("membershipId", shop.membershipId().toString()))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-phase=\"ready\""))))
                .andExpect(content().string(not(containsString("Реальная сеть"))))
                .andExpect(content().string(not(containsString("77777"))));

        assertThat(WebCardReads.loyaltyScans(jdbc)).isEqualTo(before);
    }
}
