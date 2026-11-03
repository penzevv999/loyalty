package dev.loyalty.platform.webcard;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class WebLoyaltyCardIT {

    static final UUID ORG = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1");
    static final UUID MEMBERSHIP = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void channel(DynamicPropertyRegistry registry) {
        registry.add("loyalty.channels.web.enabled", () -> "true");
        registry.add("loyalty.channels.web.subject.organization-id", ORG::toString);
        registry.add("loyalty.channels.web.subject.membership-id", MEMBERSHIP::toString);
    }

    @MockitoBean
    CustomerCardAccess access;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void subject() {
        when(access.current()).thenReturn(Optional.of(new CustomerCardSubject(ORG, MEMBERSHIP)));
    }

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void pointsCardShowsStoredProjectionAndIgnoresLotRemainderAndUrlIds() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Север & Чашка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        UUID account = seed.account(shop, "POINTS", 42L);
        seed.pointsLot(shop, account, seed.operation(shop), 5L);
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая обжарка");
        seed.program(other, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(other, "POINTS", 99_991L);
        WebCardSeed.Effects before = seed.effects();

        String body = mvc.perform(get("/card").param("membershipId", other.membershipId().toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Север &amp; Чашка")))
                .andExpect(content().string(containsString("data-phase=\"ready\"")))
                .andExpect(content().string(containsString("data-points=\"42\"")))
                .andExpect(header().string("Content-Security-Policy", containsString("style-src 'unsafe-inline'")))
                .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
                .andExpect(content().string(containsString("width=device-width")))
                .andExpect(content().string(containsString("card-shell")))
                .andExpect(content().string(containsString("--shell-max-width: 380px")))
                .andExpect(content().string(containsString("width: calc(100% - 24px)")))
                .andExpect(content().string(containsString("#FBF9F5")))
                .andExpect(content().string(containsString("#272622")))
                .andExpect(content().string(containsString("box-shadow: 0 10px 30px")))
                .andExpect(content().string(containsString("Баллы")))
                .andExpect(content().string(containsString("Карта обновляется после покупки")))
                .andExpect(content().string(containsString("после подключения")))
                .andExpect(content().string(not(containsString("Кол-во покупок"))))
                .andExpect(content().string(not(containsString("data-progress"))))
                .andExpect(content().string(not(containsString("radial-gradient"))))
                .andExpect(content().string(not(containsString("th:utext"))))
                .andExpect(content().string(not(containsString("<svg"))))
                .andExpect(content().string(not(containsString("Чужая обжарка"))))
                .andExpect(content().string(not(containsString("99991"))))
                .andExpect(content().string(not(containsString("data-points=\"5\""))))
                .andExpect(content().string(not(containsString("СекретноеИмяКлиента"))))
                .andExpect(content().string(not(containsString(shop.contactEmail()))))
                .andExpect(content().string(not(containsString(shop.membershipId().toString()))))
                .andExpect(content().string(not(containsString(other.membershipId().toString()))))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(body).doesNotContain("data:image");
        assertThat(seed.effects()).isEqualTo(before);
        assertThat(jdbc.queryForObject(
                "select balance from loyalty.account where id = ?", Long.class, account)).isEqualTo(42L);
    }

    @Test
    void stampCardShowsCycleProgressRewardsAndHistoricalPoints() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        UUID program = seed.program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        UUID stamps = seed.account(shop, "STAMPS", 1L);
        UUID cycle = seed.cycle(shop, stamps, program, 8, 6L);
        seed.reward(shop, stamps, cycle, seed.operation(shop), "AVAILABLE");
        seed.account(shop, "POINTS", 15L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-progress=\"6\"")))
                .andExpect(content().string(containsString("data-threshold=\"8\"")))
                .andExpect(content().string(containsString("06 / 08")))
                .andExpect(content().string(containsString("КАРТА ЛОЯЛЬНОСТИ")))
                .andExpect(content().string(containsString("Кол-во покупок")))
                .andExpect(content().string(containsString("Ещё 2 до следующей награды")))
                .andExpect(content().string(containsString("Карта обновляется после покупки")))
                .andExpect(content().string(containsString("Мои награды")))
                .andExpect(content().string(containsString("class=\"seg on\"")))
                .andExpect(content().string(containsString("data-reward-status=\"AVAILABLE\"")))
                .andExpect(content().string(containsString("Доступна")))
                .andExpect(content().string(containsString("Баллы")))
                .andExpect(content().string(containsString("data-historical-points=\"15\"")))
                .andExpect(content().string(not(containsString("data-progress=\"1\""))));
    }

    @Test
    void rewardStatusesAndEmptyRewardsAreVisible() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        UUID program = seed.program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        UUID stamps = seed.account(shop, "STAMPS", 0L);
        UUID cycle = seed.cycle(shop, stamps, program, 8, 0L);
        seed.reward(shop, stamps, cycle, seed.operation(shop), "REDEEMED");
        WebCardSeed.Shop empty = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Пустая витрина");
        seed.program(empty, "STAMPS", WebCardSeed.STAMP_RULES);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-reward-status=\"REDEEMED\"")))
                .andExpect(content().string(containsString("Получена")))
                .andExpect(content().string(not(containsString("Пустая витрина"))));

        jdbc.update("delete from loyalty.reward where organization_id = ?", shop.organizationId());
        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Наград пока нет")))
                .andExpect(content().string(not(containsString("data-reward-status"))));
    }

    @Test
    void revokedRewardKeepsItsCoreStatus() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        UUID program = seed.program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        UUID stamps = seed.account(shop, "STAMPS", 0L);
        UUID cycle = seed.cycle(shop, stamps, program, 8, 0L);
        seed.reward(shop, stamps, cycle, seed.operation(shop), "REVOKED");

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-reward-status=\"REVOKED\"")))
                .andExpect(content().string(containsString("Аннулирована")));
    }

    @Test
    void frozenMembershipStaysVisibleButMarkedUnusable() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 42L);
        seed.freeze(shop);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"frozen\"")))
                .andExpect(content().string(containsString("приостановлено")))
                .andExpect(content().string(containsString("data-points=\"42\"")));
    }

    @Test
    void suspendedOrganizationAndAnonymizedCustomerHideBalances() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop suspended = seed.shop(ORG, MEMBERSHIP, "Закрытая витрина");
        seed.program(suspended, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(suspended, "POINTS", 88L);
        seed.suspend(suspended);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"inactive\"")))
                .andExpect(content().string(not(containsString("Закрытая витрина"))))
                .andExpect(content().string(not(containsString("data-points"))));

        seed.clear();
        WebCardSeed.Shop anonymized = seed.shop(ORG, MEMBERSHIP, "Скрытая витрина");
        seed.program(anonymized, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(anonymized, "POINTS", 77L);
        seed.anonymize(anonymized);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"inactive\"")))
                .andExpect(content().string(not(containsString("Скрытая витрина"))))
                .andExpect(content().string(not(containsString("data-points"))))
                .andExpect(content().string(not(containsString("Карта обновляется после покупки"))));
    }

    @Test
    void missingMembershipMissingProgramAndMissingAccountDoNotInventBalances() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая обжарка");
        seed.account(other, "POINTS", 99_991L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"not-found\"")))
                .andExpect(content().string(not(containsString("Чужая обжарка"))))
                .andExpect(content().string(not(containsString("99991"))))
                .andExpect(content().string(not(containsString("Карта обновляется после покупки"))));

        seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"incomplete\"")))
                .andExpect(content().string(containsString("Северная чашка")))
                .andExpect(content().string(not(containsString("data-points"))))
                .andExpect(content().string(not(containsString("Карта обновляется после покупки"))));

        WebCardSeed.Shop shop = new WebCardSeed.Shop(ORG, null, null, MEMBERSHIP, null, null);
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ещё не открыт")))
                .andExpect(content().string(not(containsString("data-points"))));
    }

    @Test
    void zeroBalanceIsShownOnlyWhenTheProjectionExists() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 0L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-points=\"0\"")));
    }

    @Test
    void invalidProgramRulesBecomeAnErrorWithoutAStackOrBalance() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        seed.program(shop, "POINTS", "{\"earn\":1}");
        seed.account(shop, "POINTS", 42L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"error\"")))
                .andExpect(content().string(containsString("Не удалось показать карту")))
                .andExpect(content().string(not(containsString("Карта обновляется после покупки"))))
                .andExpect(content().string(not(containsString("data-points"))))
                .andExpect(content().string(not(containsString("PSQLException"))))
                .andExpect(content().string(not(containsString("INVALID_RULES"))))
                .andExpect(content().string(not(containsString(shop.contactEmail()))));
    }

    @Test
    void outOfRangeRulesMatchTheAcceptedParserAndHideBalances() throws Exception {
        String[] rules = {
                "{\"rulesSchemaVersion\":1,\"threshold\":100001}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":-1,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":0,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":31,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":101,\"pointsLifetimeDays\":30}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":0}",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":36501}"
        };
        String[] types = {"STAMPS", "POINTS", "POINTS", "POINTS", "POINTS", "POINTS", "POINTS"};
        WebCardSeed seed = new WebCardSeed(jdbc);
        for (int i = 0; i < rules.length; i++) {
            seed.clear();
            WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
            seed.program(shop, types[i], rules[i]);
            seed.account(shop, types[i], 42L);
            WebCardSeed.Effects before = seed.effects();
            mvc.perform(get("/card"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("data-phase=\"error\"")))
                    .andExpect(content().string(not(containsString("data-points"))))
                    .andExpect(content().string(not(containsString("data-progress"))))
                    .andExpect(content().string(not(containsString("data-reward-status"))))
                    .andExpect(content().string(not(containsString("data-points=\"42\""))))
                    .andExpect(content().string(not(containsString("100001"))))
                    .andExpect(content().string(not(containsString("cashbackPercent"))))
                    .andExpect(content().string(not(containsString("INVALID_RULES"))));
            assertThat(seed.effects()).isEqualTo(before);
        }
    }

    @Test
    void stampThresholdAtTheParserMaximumStaysReady() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        seed.program(shop, "STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":100000}");
        seed.account(shop, "STAMPS", 3L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"ready\"")))
                .andExpect(content().string(containsString("data-threshold=\"100000\"")))
                .andExpect(content().string(containsString("data-progress=\"3\"")));
    }
}
