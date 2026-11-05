package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.sql.DataSource;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.customer.CustomerProperties;
import dev.loyalty.platform.customer.CustomerTokens;
import dev.loyalty.platform.customerqr.CustomerQrService;
import dev.loyalty.platform.customerqr.QrPayload;
import dev.loyalty.platform.customerqr.StaffScannerProperties;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.shared.DomainFailure;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "loyalty.channels.web.enabled=true",
        "loyalty.customer.registration.enabled=true",
        "loyalty.customer.registration.sms-otp.enabled=false",
        "loyalty.customer.qr.enabled=true",
        "loyalty.customer.qr.min-interval=PT0S",
        "loyalty.customer.qr.max-per-window=100",
        "loyalty.staff.qr-scan.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CustomerQrIT {

    private static final String CODE = "cafe-enrollment-code-qr07";
    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    private static final Pattern RECOVERY = Pattern.compile("data-recovery-code=\"([^\"]+)\"");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    CustomerQrService qr;

    @Autowired
    CustomerProperties customers;

    @Autowired
    StaffScannerProperties scanner;

    @Autowired
    CustomerCookies cookies;

    @Autowired
    PlatformTransactionManager transactions;

    @AfterEach
    void clear() {
        customers.getQr().setEnabled(true);
        customers.getQr().setMinInterval(Duration.ZERO);
        scanner.getQrScan().setEnabled(true);
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void customerShowsOneTimeQrAndBaristaReadsTheMembershipWithoutFinancialWrites() throws Exception {
        assertThat(jdbc.queryForObject("select version()", String.class)).contains("PostgreSQL 17");
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        WebCardSeed.Effects before = seed.effects();
        Joined joined = register(shop, "+79990001001");
        String barista = assignBarista(shop);
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Баланс ещё не открыт")))
                .andExpect(content().string(containsString("Покажите код бариста")))
                .andExpect(content().string(containsString("/assets/customer-qr.js")))
                .andExpect(content().string(containsString("--shell-max-width: 380px")))
                .andExpect(content().string(containsString("width: calc(100% - 24px)")))
                .andExpect(content().string(containsString("width: min(100%, 280px)")))
                .andExpect(content().string(not(containsString("lq1."))))
                .andExpect(content().string(not(containsString("th:utext"))))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn();

        Issued first = issue(joined.session(), card);
        assertThat(first.payload()).startsWith("lq1.");
        assertThat(card.getResponse().getContentAsString()).doesNotContain(first.payload());
        byte[] stored = jdbc.queryForObject(
                "select token_hash from customers.customer_qr_presentation where consumed_at is null", byte[].class);
        assertThat(stored).isEqualTo(QrPayload.parse(first.payload()).orElseThrow().hash());
        assertThat(stored).isNotEqualTo(first.payload().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.columns
                where table_name = 'customer_qr_presentation'
                  and column_name in ('token', 'payload', 'raw_token')
                """, Integer.class)).isZero();
        UUID membership = jdbc.queryForObject(
                "select membership_id from customers.customer_qr_presentation", UUID.class);

        mvc.perform(get("/staff/qr").header("Authorization", "Bearer " + barista))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Включить камеру")))
                .andExpect(content().string(containsString("Код со сканера")))
                .andExpect(content().string(containsString("Считайте QR-код карты на выбранной точке.")))
                .andExpect(content().string(containsString("overflow-x: hidden")))
                .andExpect(content().string(containsString("width=device-width")))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get("/staff/qr")).andExpect(status().isUnauthorized());

        String success = verify(barista, first.payload(), shop.locationId(), shop.organizationId(), UUID.randomUUID());
        assertThat(success).contains("\"identified\":true");
        assertThat(success).contains(membership.toString());
        assertThat(success).contains("Северная чашка");
        assertThat(success).contains("ACTIVE");
        assertThat(success).doesNotContain(first.payload());
        assertThat(success).doesNotContain("+79990001001");
        assertThat(success).doesNotContain(barista);
        assertThat(success).doesNotContain("СекретноеИмяКлиента");
        assertThat(jdbc.queryForObject(
                "select consumed_by_staff_session_id is not null and consumed_at_location_id = ? from customers.customer_qr_presentation",
                Boolean.class, shop.locationId())).isTrue();

        String again = verifyRaw(barista, first.payload(), shop.locationId());
        assertThat(again).contains("QR_CONSUMED");
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where consumed_at is not null", Integer.class)).isEqualTo(1);
        assertThat(seed.effects()).isEqualTo(before);

        Issued second = issue(joined.session(), card);
        assertThat(second.payload()).isNotEqualTo(first.payload());
        assertThat(verify(barista, second.payload(), shop.locationId(), null, null)).contains("\"identified\":true");
        String script = mvc.perform(get("/assets/customer-qr.js")).andReturn().getResponse().getContentAsString();
        assertThat(script).doesNotContain("localStorage").doesNotContain("sessionStorage").doesNotContain("caches");
        assertThat(script).contains("X-QR-Expires-At").contains("X-QR-Server-Time").contains("performance.now");
        String worker = mvc.perform(get("/sw.js")).andReturn().getResponse().getContentAsString();
        assertThat(worker).doesNotContain("/card/qr").doesNotContain("lq1.");
    }

    @Test
    void firstIssueWithTheDefaultSpacingDoesNotFailClosed() throws Exception {
        customers.getQr().setMinInterval(Duration.ofSeconds(5));
        try {
            WebCardSeed seed = new WebCardSeed(jdbc);
            WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Первый");
            Joined joined = register(shop, "+79990001013");
            MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
            Issued first = issue(joined.session(), card);
            mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(card))
                            .header("Accept", "image/png, application/json"))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(content().string(containsString("QR_RATE_LIMITED")));
            assertThat(first.payload()).startsWith("lq1.");
        } finally {
            customers.getQr().setMinInterval(Duration.ZERO);
        }
    }

    @Test
    void qrExpiryStaysInsideTheCustomerSession() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Короткий");
        String barista = assignBarista(shop);
        Joined joined = register(shop, "+79990001014");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();

        assertThat(jdbc.queryForObject("""
                select expires_at > clock_timestamp() + interval '60 seconds'
                from customers.customer_session
                where verifier_hash = ?
                """, Boolean.class, CustomerTokens.sha256(joined.session().getValue(), 32))).isTrue();
        Issued full = issue(joined.session(), card);
        assertThat(jdbc.queryForObject("""
                select p.expires_at <= s.expires_at
                   and p.expires_at <= p.issued_at + interval '60 seconds'
                   and p.expires_at > p.issued_at + interval '59 seconds'
                from customers.customer_qr_presentation p
                join customers.customer_session s on s.id = p.customer_session_id
                where p.token_hash = ?
                """, Boolean.class, QrPayload.parse(full.payload()).orElseThrow().hash())).isTrue();

        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '1 hour',
                    expires_at = clock_timestamp() + interval '4 seconds'
                where verifier_hash = ?
                """, CustomerTokens.sha256(joined.session().getValue(), 32));
        MvcResult shortCard = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        MvcResult shortQr = mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(shortCard)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-QR-Refresh-After-Seconds", "0"))
                .andExpect(header().exists("X-QR-Server-Time"))
                .andReturn();
        int announced = Integer.parseInt(shortQr.getResponse().getHeader("X-QR-Ttl-Seconds"));
        assertThat(announced).isBetween(1, 4);
        assertThat(shortQr.getResponse().getHeader("X-QR-Expires-At")).doesNotContain("lq1.");
        String shortPayload = decode(shortQr.getResponse().getContentAsByteArray());
        assertThat(jdbc.queryForObject("""
                select p.expires_at <= s.expires_at
                   and p.expires_at > clock_timestamp()
                   and p.expires_at <= p.issued_at + interval '4 seconds'
                from customers.customer_qr_presentation p
                join customers.customer_session s on s.id = p.customer_session_id
                where p.token_hash = ?
                """, Boolean.class, QrPayload.parse(shortPayload).orElseThrow().hash())).isTrue();

        jdbc.update("""
                update customers.customer_session
                set expires_at = clock_timestamp() - interval '1 second'
                where verifier_hash = ?
                """, CustomerTokens.sha256(joined.session().getValue(), 32));
        mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(shortCard)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("SESSION_CLOSED")));

        Joined waiting = register(shop, "+79990001015");
        MvcResult waitingCard = mvc.perform(get("/card").cookie(waiting.session(), waiting.device())).andReturn();
        UUID waitingCustomer = jdbc.queryForObject(
                "select customer_id from customers.customer_session where verifier_hash = ?",
                UUID.class, CustomerTokens.sha256(waiting.session().getValue(), 32));
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, waitingCustomer);
            expireSessionSoon(hold, waitingCustomer);
            ExecutorService waiter = Executors.newSingleThreadExecutor();
            try {
                Future<Object> scan = waiter.submit(() -> {
                    try {
                        return qr.issue(waiting.session().getValue());
                    } catch (DomainFailure failure) {
                        return failure.code();
                    }
                });
                assertThat(awaitLockWait(scan)).isTrue();
                Thread.sleep(1500);
                hold.commit();
                assertThat(scan.get(10, TimeUnit.SECONDS)).isEqualTo("SESSION_CLOSED");
            } finally {
                waiter.shutdownNow();
                hold.rollback();
            }
        }

        Joined consumed = register(shop, "+79990001016");
        MvcResult consumedCard = mvc.perform(get("/card").cookie(consumed.session(), consumed.device())).andReturn();
        Issued live = issue(consumed.session(), consumedCard);
        UUID consumedCustomer = jdbc.queryForObject(
                "select customer_id from customers.customer_session where verifier_hash = ?",
                UUID.class, CustomerTokens.sha256(consumed.session().getValue(), 32));
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, consumedCustomer);
            expireSessionSoon(hold, consumedCustomer);
            ExecutorService waiter = Executors.newSingleThreadExecutor();
            try {
                Future<Object> scan = waiter.submit(() -> {
                    try {
                        return qr.consume(principal(shop), live.payload(), shop.locationId());
                    } catch (DomainFailure failure) {
                        return failure.code();
                    }
                });
                assertThat(awaitLockWait(scan)).isTrue();
                Thread.sleep(1500);
                hold.commit();
                assertThat(scan.get(10, TimeUnit.SECONDS)).isEqualTo("QR_EXPIRED");
            } finally {
                waiter.shutdownNow();
                hold.rollback();
            }
        }
        assertThat(jdbc.queryForObject("""
                select consumed_at is null from customers.customer_qr_presentation where token_hash = ?
                """, Boolean.class, QrPayload.parse(live.payload()).orElseThrow().hash())).isTrue();
        assertThat(verifyRaw(barista, live.payload(), shop.locationId())).contains("QR_EXPIRED");
    }

    @Test
    void issuanceRejectsClosedSessionsAndDoesNotTrustAPostedMembership() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Своя");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая");
        Joined joined = register(shop, "+79990001002");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();

        mvc.perform(post("/card/qr").with(csrf(card)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("SESSION_CLOSED")));
        mvc.perform(post("/card/qr").cookie(joined.session()).param("membershipId", other.membershipId().toString()))
                .andExpect(status().isForbidden());

        issue(joined.session(), card, other.membershipId());
        assertThat(jdbc.queryForObject(
                "select membership_id from customers.customer_qr_presentation", UUID.class))
                .isNotEqualTo(other.membershipId());

        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 minute'
                """);
        mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(card)))
                .andExpect(status().isForbidden());

        customers.getQr().setEnabled(false);
        try {
            mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(card)))
                    .andExpect(status().isNotFound())
                    .andExpect(content().string(containsString("QR_DISABLED")));
        } finally {
            customers.getQr().setEnabled(true);
        }
    }

    @Test
    void frozenAndForeignAndUnauthorizedScansDoNotConsume() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Домашняя");
        seed.program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая");
        Joined joined = register(shop, "+79990001003");
        String barista = assignBarista(shop);
        String stranger = assignBarista(other);
        String idle = unassignedStaff();
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        Issued issued = issue(joined.session(), card);
        UUID membership = jdbc.queryForObject(
                "select membership_id from customers.customer_session where revoked_at is null", UUID.class);

        String foreign = verifyRaw(stranger, issued.payload(), other.locationId());
        assertThat(foreign).contains("QR_REJECTED").doesNotContain(membership.toString());
        String unauthorized = verifyRaw(idle, issued.payload(), shop.locationId());
        assertThat(unauthorized).contains("QR_REJECTED");
        assertThat(verifyRaw(barista, "not-a-qr", shop.locationId())).contains("QR_REJECTED");
        assertThat(jdbc.queryForObject(
                "select consumed_at is null from customers.customer_qr_presentation", Boolean.class)).isTrue();

        jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.organizationId(), shop.staffId());
        assertThat(verifyRaw(barista, issued.payload(), shop.locationId())).contains("QR_REJECTED");
        jdbc.update("""
                update organizations.staff_role
                set status = 'ACTIVE', revoked_at = null
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.organizationId(), shop.staffId());

        jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'SECURITY', version = version + 1
                where id = ?
                """, membership);
        assertThat(verifyRaw(barista, issued.payload(), shop.locationId())).contains("QR_INACTIVE");
        mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(card)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("QR_UNAVAILABLE")));
        assertThat(jdbc.queryForObject(
                "select consumed_at is null from customers.customer_qr_presentation", Boolean.class)).isTrue();
    }

    @Test
    void logoutRecoveryAndRenewalRevokeThePreviousPresentation() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Смена");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        String barista = assignBarista(shop);

        Joined loggedOut = register(shop, "+79990001004");
        MvcResult card = mvc.perform(get("/card").cookie(loggedOut.session(), loggedOut.device())).andReturn();
        Issued issued = issue(loggedOut.session(), card);
        mvc.perform(post("/session/logout").cookie(loggedOut.session(), loggedOut.device()).with(csrf(card)))
                .andExpect(status().isSeeOther());
        assertThat(verifyRaw(barista, issued.payload(), shop.locationId())).contains("QR_REVOKED");

        Joined recovered = register(shop, "+79990001005");
        MvcResult secondCard = mvc.perform(get("/card").cookie(recovered.session(), recovered.device())).andReturn();
        Issued beforeRecovery = issue(recovered.session(), secondCard);
        MvcResult form = mvc.perform(get("/recover")).andReturn();
        MvcResult after = mvc.perform(post("/recover").with(csrf(form)).param("code", recovered.recovery())
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.20");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(verifyRaw(barista, beforeRecovery.payload(), shop.locationId())).contains("QR_REVOKED");
        Cookie renewed = after.getResponse().getCookie(cookies.sessionName());
        MvcResult renewedCard = mvc.perform(get("/card").cookie(renewed, after.getResponse().getCookie(cookies.deviceName()))).andReturn();
        Issued afterRecovery = issue(renewed, renewedCard);
        assertThat(verify(barista, afterRecovery.payload(), shop.locationId(), null, null)).contains("\"identified\":true");

        Joined rotated = register(shop, "+79990001006");
        MvcResult third = mvc.perform(get("/card").cookie(rotated.session(), rotated.device())).andReturn();
        Issued old = issue(rotated.session(), third);
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 minute'
                where revoked_at is null
                """);
        MvcResult refreshed = mvc.perform(get("/card").cookie(rotated.session(), rotated.device())
                        .header("Sec-Fetch-Site", "none")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(verifyRaw(barista, old.payload(), shop.locationId())).doesNotContain("\"identified\":true");
        Cookie fresh = refreshed.getResponse().getCookie(cookies.sessionName());
        assertThat(fresh).isNotNull();
        Issued replacement = issue(fresh, refreshed);
        assertThat(verify(barista, replacement.payload(), shop.locationId(), null, null)).contains("\"identified\":true");
    }

    @Test
    void reissueRevokesOnlyTheSameSessionAndRateLimitKeepsTheCurrentCode() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Повтор");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        String barista = assignBarista(shop);
        Joined joined = register(shop, "+79990001007");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        Issued first = issue(joined.session(), card);
        UUID customer = jdbc.queryForObject(
                "select customer_id from customers.customer_session where revoked_at is null", UUID.class);
        UUID otherSession = UUID.randomUUID();
        byte[] otherHash = CustomerTokens.sha256(CustomerTokens.url(32), 32);
        jdbc.update("""
                insert into customers.customer_session
                    (id, customer_id, organization_id, membership_id, verifier_hash, created_at, expires_at)
                select ?, customer_id, organization_id, membership_id, ?, clock_timestamp(), clock_timestamp() + interval '1 hour'
                from customers.customer_session
                where customer_id = ? and revoked_at is null
                """, otherSession, otherHash, customer);
        byte[] otherToken = new byte[32];
        new java.security.SecureRandom().nextBytes(otherToken);
        jdbc.update("""
                insert into customers.customer_qr_presentation (
                    presentation_id, organization_id, customer_id, membership_id, customer_session_id,
                    token_hash, issued_at, expires_at)
                select ?, organization_id, customer_id, membership_id, ?, ?, clock_timestamp(), clock_timestamp() + interval '1 minute'
                from customers.customer_session where id = ?
                """, UUID.randomUUID(), otherSession, sha(otherToken), otherSession);

        Issued second = issue(joined.session(), card);
        assertThat(verifyRaw(barista, first.payload(), shop.locationId())).contains("QR_REVOKED");
        assertThat(jdbc.queryForObject(
                "select revoked_at is null from customers.customer_qr_presentation where customer_session_id = ?",
                Boolean.class, otherSession)).isTrue();
        assertThat(verify(barista, second.payload(), shop.locationId(), null, null)).contains("\"identified\":true");

        customers.getQr().setMinInterval(Duration.ofHours(1));
        try {
            jdbc.update("""
                    update customers.customer_qr_presentation
                    set issued_at = clock_timestamp() - interval '2 hours'
                    where customer_session_id in (
                        select id from customers.customer_session where verifier_hash = ?)
                    """, CustomerTokens.sha256(joined.session().getValue(), 32));
            MvcResult limitedCard = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
            Issued kept = issue(joined.session(), limitedCard);
            mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(limitedCard)))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(content().string(containsString("QR_RATE_LIMITED")));
            assertThat(verify(barista, kept.payload(), shop.locationId(), null, null)).contains("\"identified\":true");
        } finally {
            customers.getQr().setMinInterval(Duration.ZERO);
        }
    }

    @Test
    void disabledScannerRejectsWithoutConsumingAndDemoSubjectCannotIssue() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Флаг");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        String barista = assignBarista(shop);
        Joined joined = register(shop, "+79990001008");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        Issued issued = issue(joined.session(), card);
        scanner.getQrScan().setEnabled(false);
        try {
            mvc.perform(get("/staff/qr").header("Authorization", "Bearer " + barista))
                    .andExpect(status().isNotFound());
            assertThat(verifyRaw(barista, issued.payload(), shop.locationId())).contains("QR_DISABLED");
            assertThat(jdbc.queryForObject(
                    "select consumed_at is null from customers.customer_qr_presentation", Boolean.class)).isTrue();
        } finally {
            scanner.getQrScan().setEnabled(true);
        }

        WebCardSeed.Shop demo = seed.shop(LocalDemoFixture.ORGANIZATION_ID, LocalDemoFixture.MEMBERSHIP_ID, "Демо");
        String token = CustomerTokens.url(32);
        jdbc.update("""
                insert into customers.customer_session
                    (id, customer_id, organization_id, membership_id, verifier_hash, created_at, expires_at)
                values (?, ?, ?, ?, ?, clock_timestamp(), clock_timestamp() + interval '1 hour')
                """, UUID.randomUUID(), demo.customerId(), demo.organizationId(), demo.membershipId(),
                CustomerTokens.sha256(token, 32));
        Cookie demoSession = new Cookie(cookies.sessionName(), token);
        MvcResult demoCard = mvc.perform(get("/card").cookie(demoSession)).andReturn();
        mvc.perform(post("/card/qr").cookie(demoSession).with(csrf(demoCard)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("QR_UNAVAILABLE")));
    }

    @Test
    void parallelConsumesAndLockWaitsLeaveOneConsistentRow() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Гонка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        String barista = assignBarista(shop);
        Joined joined = register(shop, "+79990001009");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        Issued issued = issue(joined.session(), card);
        StaffPrincipal principal = principal(shop);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> left = pool.submit(() -> consumeAfter(barrier, principal, issued.payload(), shop.locationId()));
            Future<Object> right = pool.submit(() -> consumeAfter(barrier, principal, issued.payload(), shop.locationId()));
            Object first = left.get(15, TimeUnit.SECONDS);
            Object second = right.get(15, TimeUnit.SECONDS);
            assertThat(java.util.List.of(first, second)).anyMatch(CustomerQrService.Scan.class::isInstance);
            assertThat(java.util.List.of(first, second)).anyMatch("QR_CONSUMED"::equals);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where consumed_at is not null",
                Integer.class)).isEqualTo(1);

        Joined rollback = register(shop, "+79990001010");
        MvcResult rollbackCard = mvc.perform(get("/card").cookie(rollback.session(), rollback.device())).andReturn();
        Issued pending = issue(rollback.session(), rollbackCard);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            qr.consume(principal, pending.payload(), shop.locationId());
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("""
                select consumed_at is null from customers.customer_qr_presentation
                where token_hash = ?
                """, Boolean.class, QrPayload.parse(pending.payload()).orElseThrow().hash())).isTrue();
        assertThat(verify(barista, pending.payload(), shop.locationId(), null, null))
                .contains("\"identified\":true");

        Joined expired = register(shop, "+79990001011");
        MvcResult expiredCard = mvc.perform(get("/card").cookie(expired.session(), expired.device())).andReturn();
        Issued shortLived = issue(expired.session(), expiredCard);
        UUID customer = jdbc.queryForObject(
                "select customer_id from customers.customer_session where verifier_hash = ?",
                UUID.class, CustomerTokens.sha256(expired.session().getValue(), 32));
        jdbc.update("""
                update customers.customer_qr_presentation
                set expires_at = clock_timestamp() + interval '2 seconds'
                where token_hash = ?
                """, QrPayload.parse(shortLived.payload()).orElseThrow().hash());
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, customer);
            ExecutorService waiter = Executors.newSingleThreadExecutor();
            try {
                Future<Object> scan = waiter.submit(() -> {
                    try {
                        return qr.consume(principal, shortLived.payload(), shop.locationId());
                    } catch (DomainFailure failure) {
                        return failure.code();
                    }
                });
                assertThat(awaitLockWait(scan)).isTrue();
                Thread.sleep(2500);
                hold.commit();
                assertThat(scan.get(10, TimeUnit.SECONDS)).isEqualTo("QR_EXPIRED");
            } finally {
                waiter.shutdownNow();
                hold.rollback();
            }
        }
        assertThat(jdbc.queryForObject(
                "select consumed_at is null from customers.customer_qr_presentation where token_hash = ?",
                Boolean.class, QrPayload.parse(shortLived.payload()).orElseThrow().hash())).isTrue();

        Joined racing = register(shop, "+79990001012");
        MvcResult racingCard = mvc.perform(get("/card").cookie(racing.session(), racing.device())).andReturn();
        issue(racing.session(), racingCard);
        UUID racingCustomer = jdbc.queryForObject(
                "select customer_id from customers.customer_session where verifier_hash = ?",
                UUID.class, CustomerTokens.sha256(racing.session().getValue(), 32));
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, racingCustomer);
            ExecutorService waiter = Executors.newSingleThreadExecutor();
            try {
                Future<Object> scan = waiter.submit(() -> {
                    try {
                        return qr.issue(racing.session().getValue());
                    } catch (DomainFailure failure) {
                        return failure.code();
                    }
                });
                assertThat(awaitLockWait(scan)).isTrue();
                revokeCustomer(hold, racingCustomer);
                hold.commit();
                assertThat(scan.get(10, TimeUnit.SECONDS)).isEqualTo("SESSION_CLOSED");
            } finally {
                waiter.shutdownNow();
                hold.rollback();
            }
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.customer_qr_presentation
                where customer_id = ? and consumed_at is null and revoked_at is null
                """, Integer.class, racingCustomer)).isZero();
    }

    private Object consumeAfter(CyclicBarrier barrier, StaffPrincipal principal, String payload, UUID location) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try {
            return qr.consume(principal, payload, location);
        } catch (DomainFailure failure) {
            return failure.code();
        }
    }

    private Joined register(WebCardSeed.Shop shop, String phone) throws Exception {
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, shop.organizationId(), CODE);
        MvcResult form = mvc.perform(get("/join/" + CODE).with(remote("203.0.113.10"))).andReturn();
        MvcResult joined = mvc.perform(post("/join/" + CODE)
                        .param("phone", phone)
                        .param("accepted", "true")
                        .with(csrf(form))
                        .with(remote("203.0.113.10")))
                .andExpect(status().isOk())
                .andReturn();
        return new Joined(
                joined.getResponse().getCookie(cookies.sessionName()),
                joined.getResponse().getCookie(cookies.deviceName()),
                recovery(joined.getResponse().getContentAsString()));
    }

    private Issued issue(Cookie session, MvcResult page) throws Exception {
        return issue(session, page, null);
    }

    private Issued issue(Cookie session, MvcResult page, UUID ignoredMembership) throws Exception {
        var request = post("/card/qr").cookie(session).with(csrf(page));
        if (ignoredMembership != null) {
            request.param("membershipId", ignoredMembership.toString());
        }
        MvcResult result = mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-QR-Ttl-Seconds", "60"))
                .andExpect(header().string("X-QR-Refresh-After-Seconds", "45"))
                .andExpect(header().exists("X-QR-Server-Time"))
                .andExpect(header().exists("X-QR-Expires-At"))
                .andReturn();
        for (String name : result.getResponse().getHeaderNames()) {
            String value = result.getResponse().getHeader(name);
            if (value != null) {
                assertThat(value).doesNotContain("lq1.");
            }
        }
        byte[] png = result.getResponse().getContentAsByteArray();
        assertThat(png).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4e, (byte) 0x47);
        return new Issued(decode(png), png);
    }

    private String verify(String token, String payload, UUID locationId, UUID ignoredOrganization, UUID ignoredMembership) throws Exception {
        String body = verifyRaw(token, payload, locationId, ignoredOrganization, ignoredMembership);
        assertThat(body).contains("\"identified\":true");
        return body;
    }

    private String verifyRaw(String token, String payload, UUID locationId) throws Exception {
        MvcResult result = mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, locationId, null, null)))
                .andReturn();
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
        return result.getResponse().getContentAsString();
    }

    private String verifyRaw(String token, String payload, UUID locationId, UUID organizationId, UUID membershipId) throws Exception {
        MvcResult result = mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, locationId, organizationId, membershipId)))
                .andReturn();
        return result.getResponse().getContentAsString();
    }

    private static String body(String payload, UUID locationId, UUID organizationId, UUID membershipId) {
        StringBuilder json = new StringBuilder();
        json.append("{\"payload\":\"").append(payload).append("\",\"locationId\":\"")
                .append(locationId).append('"');
        if (organizationId != null) {
            json.append(",\"organizationId\":\"").append(organizationId).append('"');
        }
        if (membershipId != null) {
            json.append(",\"membershipId\":\"").append(membershipId).append('"');
        }
        json.append('}');
        return json.toString();
    }

    private String assignBarista(WebCardSeed.Shop shop) {
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, shop.organizationId(), shop.staffId());
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, shop.organizationId(), shop.staffId(), shop.locationId());
        return staffSessionOnly(shop);
    }

    private String staffSessionOnly(WebCardSeed.Shop shop) {
        String token = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, shop.staffId(), OpaqueTokens.sha256(token).orElseThrow());
        return token;
    }

    private String unassignedStaff() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "idle" + suffix, WebCardSeed.PASSWORD_HASH);
        String token = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, staff, OpaqueTokens.sha256(token).orElseThrow());
        return token;
    }

    private StaffPrincipal principal(WebCardSeed.Shop shop) {
        UUID sessionId = jdbc.queryForObject("""
                select id from identity.staff_session
                where staff_user_id = ? and revoked_at is null
                order by created_at desc
                limit 1
                """, UUID.class, shop.staffId());
        return new StaffPrincipal(shop.staffId(), sessionId);
    }

    private static String decode(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        LuminanceSource source = new BufferedImageLuminanceSource(image);
        java.util.Map<DecodeHintType, ?> hints = java.util.Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        try {
            return new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(source)), hints).getText();
        } catch (NotFoundException ex) {
            return new MultiFormatReader().decode(
                    new BinaryBitmap(new GlobalHistogramBinarizer(source)), hints).getText();
        }
    }

    private static byte[] sha(byte[] secret) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-256").digest(secret);
    }

    private boolean awaitLockWait(Future<?> blocked) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (blocked.isDone()) {
                return false;
            }
            Integer waiting = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity
                    where datname = current_database()
                      and wait_event_type = 'Lock'
                      and pid <> pg_backend_pid()
                    """, Integer.class);
            if (waiting != null && waiting > 0) {
                return true;
            }
            Thread.sleep(40);
        }
        return false;
    }

    private static void expireSessionSoon(Connection connection, UUID customer) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '1 hour',
                    expires_at = clock_timestamp() + interval '1 second'
                where customer_id = ? and revoked_at is null
                """)) {
            statement.setObject(1, customer);
            statement.executeUpdate();
        }
    }

    private static void lockCustomer(Connection connection, UUID customer) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "select id from customers.customer where id = ? for update")) {
            statement.setObject(1, customer);
            statement.execute();
        }
    }

    private static void revokeCustomer(Connection connection, UUID customer) throws Exception {
        try (PreparedStatement sessions = connection.prepareStatement("""
                update customers.customer_session
                set revoked_at = clock_timestamp()
                where customer_id = ? and revoked_at is null
                """)) {
            sessions.setObject(1, customer);
            sessions.executeUpdate();
        }
        try (PreparedStatement presentations = connection.prepareStatement("""
                update customers.customer_qr_presentation
                set revoked_at = clock_timestamp()
                where customer_id = ? and revoked_at is null and consumed_at is null
                """)) {
            presentations.setObject(1, customer);
            presentations.executeUpdate();
        }
    }

    private static RequestPostProcessor csrf(MvcResult page) {
        String html;
        try {
            html = page.getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException ex) {
            throw new AssertionError(ex);
        }
        Matcher matcher = CSRF.matcher(html);
        if (!matcher.find()) {
            throw new AssertionError("csrf field missing");
        }
        String token = matcher.group(1);
        Cookie cookie = page.getResponse().getCookie("customer-csrf");
        return request -> {
            request.setParameter("_csrf", token);
            if (cookie != null) {
                request.setCookies(append(request, cookie));
            }
            return request;
        };
    }

    private static Cookie[] append(MockHttpServletRequest request, Cookie cookie) {
        Cookie[] existing = request.getCookies();
        if (existing == null || existing.length == 0) {
            return new Cookie[] {cookie};
        }
        Cookie[] combined = new Cookie[existing.length + 1];
        System.arraycopy(existing, 0, combined, 0, existing.length);
        combined[existing.length] = cookie;
        return combined;
    }

    private static RequestPostProcessor remote(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }

    private static String recovery(String html) {
        Matcher matcher = RECOVERY.matcher(html);
        if (!matcher.find()) {
            throw new AssertionError("recovery code missing");
        }
        return matcher.group(1);
    }

    private record Joined(Cookie session, Cookie device, String recovery) {
    }

    private record Issued(String payload, byte[] png) {
    }
}
