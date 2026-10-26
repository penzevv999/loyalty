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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class WebCardCopyIT {

    static final UUID ORG = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1");
    static final UUID MEMBERSHIP = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void copy(DynamicPropertyRegistry registry) {
        registry.add("loyalty.channels.web.enabled", () -> "true");
        registry.add("loyalty.channels.web.subject.organization-id", ORG::toString);
        registry.add("loyalty.channels.web.subject.membership-id", MEMBERSHIP::toString);
        registry.add("loyalty.web-card.ui.page-title", () -> "<script>t</script>");
        registry.add("loyalty.web-card.ui.labels.points", () -> "ОчкиВитрины");
        registry.add("loyalty.web-card.ui.labels.purchase-count", () -> "Визиты");
        registry.add("loyalty.web-card.ui.messages.not-found", () -> "<script>alert(1)</script>");
        registry.add("loyalty.web-card.ui.messages.qr-pending", () -> "QR & <b>x</b>");
        registry.add("loyalty.web-card.ui.messages.reward-progress", () -> "Осталось {remaining}<img src=x onerror=alert(1)>");
        registry.add("loyalty.web-card.ui.messages.empty-rewards", () -> "Пусто & <i>");
        registry.add("loyalty.web-card.ui.accessibility.stamp-progress", () -> "метка\"><script>");
        registry.add("loyalty.web-card.ui.footer", () -> "подвал <script>");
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
    void externalCopyOverridesLabelsAndCannotInjectMarkup() throws Exception {
        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-phase=\"not-found\"")))
                .andExpect(content().string(containsString("&lt;script&gt;alert(1)&lt;/script&gt;")))
                .andExpect(content().string(containsString("&lt;script&gt;t&lt;/script&gt;")))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString("подвал"))));

        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(ORG, MEMBERSHIP, "Северная чашка");
        UUID program = seed.program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        UUID stamps = seed.account(shop, "STAMPS", 1L);
        UUID cycle = seed.cycle(shop, stamps, program, 8, 6L);
        seed.reward(shop, stamps, cycle, seed.operation(shop), "AVAILABLE");
        seed.account(shop, "POINTS", 15L);

        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Визиты")))
                .andExpect(content().string(containsString("ОчкиВитрины")))
                .andExpect(content().string(containsString("06 / 08")))
                .andExpect(content().string(containsString("data-historical-points=\"15\"")))
                .andExpect(content().string(containsString("Осталось 2&lt;img src=x onerror=alert(1)&gt;")))
                .andExpect(content().string(containsString("QR &amp; &lt;b&gt;x&lt;/b&gt;")))
                .andExpect(content().string(containsString("aria-label=\"метка&quot;&gt;&lt;script&gt;\"")))
                .andExpect(content().string(containsString("подвал &lt;script&gt;")))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString("<img"))))
                .andExpect(content().string(not(containsString("<b>x</b>"))));

        jdbc.update("delete from loyalty.reward where organization_id = ?", shop.organizationId());
        mvc.perform(get("/card"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Пусто &amp; &lt;i&gt;")))
                .andExpect(content().string(not(containsString("<i>"))));
    }
}
