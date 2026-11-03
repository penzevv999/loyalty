package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.loyalty.platform.customer.CustomerRegistrationService;
import dev.loyalty.platform.customer.CustomerSessionService;
import dev.loyalty.platform.customer.CustomerTokens;
import dev.loyalty.platform.customer.PhoneSealer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "loyalty.channels.web.enabled=true",
        "loyalty.customer.registration.enabled=true",
        "loyalty.customer.registration.sms-otp.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CustomerJourneyIT {

    private static final String CODE = "cafe-enrollment-code-0001";
    private static final String PHONE = "+79991234567";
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
    CustomerRegistrationService registration;

    @Autowired
    CustomerSessionService sessions;

    @Autowired
    PhoneSealer phones;

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void registersUnverifiedPhoneAndKeepsAnotherCustomersBalanceClosed() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        seed.program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(shop, "POINTS", 99_999L);
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая обжарка");
        seed.program(other, "POINTS", WebCardSeed.POINTS_RULES);
        seed.account(other, "POINTS", 88_888L);
        enroll(shop.organizationId());
        jdbc.update("update customers.customer set phone_lookup_hmac = ? where id = ?", phones.lookup(PHONE), shop.customerId());
        WebCardSeed.Effects before = seed.effects();
        assertThat(jdbc.queryForObject("select version()", String.class)).contains("PostgreSQL 17");

        MvcResult joined = submitJoin(CODE, PHONE, true, "198.51.100.10");
        String body = joined.getResponse().getContentAsString();
        String recovery = recoveryCode(body);
        Cookie session = joined.getResponse().getCookie("__Host-customer-session");
        Cookie device = joined.getResponse().getCookie("__Host-customer-device");
        String setCookies = String.join("\n", joined.getResponse().getHeaders("Set-Cookie"));

        assertThat(joined.getResponse().getStatus()).isEqualTo(200);
        assertThat(body).contains("data-recovery-code");
        assertThat(body).doesNotContain(PHONE);
        assertThat(body).doesNotContain(session.getValue());
        assertThat(body).doesNotContain("99999");
        assertThat(setCookies).contains("HttpOnly").contains("Secure").contains("SameSite=Lax").contains("Path=/");
        assertThat(setCookies).doesNotContain("Domain=");
        assertThat(joined.getResponse().getHeader("Cache-Control")).contains("no-store");
        assertThat(seed.effects()).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.customer
                where phone_lookup_hmac is null and phone_verified_at is null
                """, Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select verification_state from customers.unverified_contact_claim", String.class)).isEqualTo("UNVERIFIED");
        assertThat(jdbc.queryForObject(
                "select phone_verified_at is not null from customers.customer where id = ?",
                Boolean.class, shop.customerId())).isTrue();

        UUID membership = jdbc.queryForObject(
                "select membership_id from customers.customer_session where revoked_at is null", UUID.class);
        jdbc.update("""
                insert into loyalty.account (organization_id, membership_id, asset_type, balance, version)
                values (?, ?, 'POINTS', 42, 1)
                """, shop.organizationId(), membership);
        WebCardSeed.Effects funded = seed.effects();

        mvc.perform(get("/card").cookie(session, device).param("membershipId", other.membershipId().toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-points=\"42\"")))
                .andExpect(content().string(containsString("Северная чашка")))
                .andExpect(content().string(not(containsString("99999"))))
                .andExpect(content().string(not(containsString("88888"))))
                .andExpect(content().string(not(containsString("Чужая обжарка"))))
                .andExpect(content().string(not(containsString("СекретноеИмяКлиента"))))
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                """);
        MvcResult refreshed = mvc.perform(get("/card").cookie(session, device)
                        .header("Sec-Fetch-Site", "none")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-points=\"42\"")))
                .andReturn();
        Cookie renewedSession = refreshed.getResponse().getCookie("__Host-customer-session");
        Cookie renewedDevice = refreshed.getResponse().getCookie("__Host-customer-device");
        assertThat(renewedSession).isNotNull();
        assertThat(renewedSession.getValue()).isNotEqualTo(session.getValue());
        assertThat(seed.effects()).isEqualTo(funded);

        mvc.perform(get("/card").cookie(session, device))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-points=\"42\""))));

        MvcResult recovered = mvc.perform(post("/recover")
                        .with(csrf(mvc.perform(get("/recover").with(remote("198.51.100.20"))).andReturn()))
                        .with(remote("198.51.100.20"))
                        .param("code", recovery))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-recovery-code")))
                .andReturn();
        String nextCode = recoveryCode(recovered.getResponse().getContentAsString());
        assertThat(nextCode).isNotEqualTo(recovery);
        Cookie recoveredSession = recovered.getResponse().getCookie("__Host-customer-session");
        mvc.perform(get("/card").cookie(recoveredSession, recovered.getResponse().getCookie("__Host-customer-device")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-points=\"42\"")))
                .andExpect(content().string(not(containsString(other.membershipId().toString()))));
        mvc.perform(post("/recover")
                        .with(csrf(mvc.perform(get("/recover").with(remote("198.51.100.21"))).andReturn()))
                        .with(remote("198.51.100.21"))
                        .param("code", recovery))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(not(containsString("data-points"))));
        mvc.perform(post("/recover")
                        .with(csrf(mvc.perform(get("/recover").with(remote("198.51.100.22"))).andReturn()))
                        .with(remote("198.51.100.22"))
                        .param("code", PHONE))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(not(containsString("data-points=\"42\""))));
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer where phone_lookup_hmac is null", Integer.class)).isEqualTo(1);
        assertThat(seed.effects()).isEqualTo(funded);

        MvcResult card = mvc.perform(get("/card").cookie(recoveredSession)).andReturn();
        mvc.perform(post("/session/logout").with(csrf(card)).cookie(recoveredSession, recovered.getResponse().getCookie("__Host-customer-device")))
                .andExpect(status().isSeeOther());
        mvc.perform(get("/card")
                        .cookie(recoveredSession, recovered.getResponse().getCookie("__Host-customer-device"))
                        .header("Sec-Fetch-Site", "none")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-points=\"42\""))));
    }

    @Test
    void rejectsBadPhoneConsentFlagGapsAndCrossSiteRefresh() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Закрытая");
        enroll(shop.organizationId());
        int customers = countCustomers();

        submitJoin(CODE, "12345", true, "198.51.100.30");
        MvcResult badPhone = submitJoin(CODE, "12345", true, "198.51.100.30");
        assertThat(badPhone.getResponse().getStatus()).isEqualTo(400);
        assertThat(badPhone.getResponse().getContentAsString()).doesNotContain("12345");
        MvcResult noConsent = submitJoin(CODE, PHONE, false, "198.51.100.30");
        assertThat(noConsent.getResponse().getStatus()).isEqualTo(400);
        mvc.perform(post("/join/" + CODE).param("phone", PHONE).param("accepted", "true").with(remote("198.51.100.30")))
                .andExpect(status().isForbidden());
        assertThat(countCustomers()).isEqualTo(customers);

        jdbc.update("update organizations.organization set approval_status = 'SUSPENDED' where id = ?", shop.organizationId());
        mvc.perform(get("/join/" + CODE)).andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("Закрытая"))));

        mvc.perform(get("/join/missing-enrollment-code-00"))
                .andExpect(status().isNotFound());

        enroll(shop.organizationId());
        jdbc.update("update organizations.organization set approval_status = 'APPROVED' where id = ?", shop.organizationId());
        MvcResult ok = submitJoin(CODE, PHONE, true, "198.51.100.32");
        Cookie device = ok.getResponse().getCookie("__Host-customer-device");
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                """);
        mvc.perform(get("/card").cookie(device)
                        .header("Sec-Fetch-Site", "cross-site")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("Продолжить")))
                .andExpect(content().string(not(containsString("data-points"))));
    }

    @Test
    void rotatesOnceForConcurrentTabsAndRejectsReplayIdleAndAbsoluteExpiry() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Параллель");
        enroll(shop.organizationId());
        CustomerRegistrationService.RegistrationResult created = registration.register(CODE, PHONE, true);
        UUID customer = jdbc.queryForObject(
                "select customer_id from customers.customer_session", UUID.class);
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                """);
        String device = created.access().deviceToken();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CustomerSessionService.OpenResult> first = pool.submit(() -> refresh(barrier, device));
            Future<CustomerSessionService.OpenResult> second = pool.submit(() -> refresh(barrier, device));
            CustomerSessionService.OpenResult left = first.get();
            CustomerSessionService.OpenResult right = second.get();
            assertThat(left.kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.OPEN);
            assertThat(right.kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.OPEN);
            assertThat(left.deviceToken()).isEqualTo(right.deviceToken());
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.trusted_device_grant where customer_id = ?",
                Integer.class, customer)).isEqualTo(2);
        OffsetDateTime original = jdbc.queryForObject("""
                select absolute_expires_at from customers.trusted_device_grant
                where customer_id = ? and revoked_at is null
                """, OffsetDateTime.class, customer);
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.trusted_device_grant
                where customer_id = ? and absolute_expires_at = ?
                """, Integer.class, customer, original)).isEqualTo(2);

        jdbc.update("""
                update customers.trusted_device_grant
                set grace_until = clock_timestamp() - interval '1 minute'
                where customer_id = ? and revoked_at is not null
                """, customer);
        assertThat(sessions.open(null, device, true).kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.trusted_device_grant
                where customer_id = ? and revoked_at is null
                """, Integer.class, customer)).isZero();

        CustomerRegistrationService.RegistrationResult again = registration.register(CODE, "+79990000002", true);
        UUID secondCustomer = jdbc.queryForObject("""
                select customer_id from customers.trusted_device_grant
                where verifier_hash = ?
                """, UUID.class, CustomerTokens.sha256(again.access().deviceToken(), 32));
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                where customer_id = ?
                """, secondCustomer);
        jdbc.update("""
                update customers.trusted_device_grant
                set issued_at = clock_timestamp() - interval '10 days',
                    idle_expires_at = clock_timestamp() - interval '1 day',
                    absolute_expires_at = clock_timestamp() + interval '10 days'
                where customer_id = ?
                """, secondCustomer);
        assertThat(sessions.open(null, again.access().deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);

        CustomerRegistrationService.RegistrationResult third = registration.register(CODE, "+79990000003", true);
        UUID thirdCustomer = jdbc.queryForObject("""
                select customer_id from customers.trusted_device_grant
                where verifier_hash = ?
                """, UUID.class, CustomerTokens.sha256(third.access().deviceToken(), 32));
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '200 days',
                    expires_at = clock_timestamp() - interval '1 day'
                where customer_id = ?
                """, thirdCustomer);
        jdbc.update("""
                update customers.trusted_device_grant
                set issued_at = clock_timestamp() - interval '200 days',
                    idle_expires_at = clock_timestamp() - interval '20 days',
                    absolute_expires_at = clock_timestamp() - interval '1 day'
                where customer_id = ?
                """, thirdCustomer);
        assertThat(sessions.open(null, third.access().deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(seed.effects().operation()).isZero();
    }

    @Test
    void concurrentRegistrationAndRecoveryStayOnOneMembership() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Атомарная");
        enroll(shop.organizationId());
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CustomerRegistrationService.RegistrationResult> first = pool.submit(() -> {
                barrier.await();
                return registration.register(CODE, PHONE, true);
            });
            Future<CustomerRegistrationService.RegistrationResult> second = pool.submit(() -> {
                barrier.await();
                return registration.register(CODE, PHONE, true);
            });
            assertThat(first.get().kind()).isEqualTo(CustomerRegistrationService.RegistrationResult.Kind.CREATED);
            assertThat(second.get().kind()).isEqualTo(CustomerRegistrationService.RegistrationResult.Kind.CREATED);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.customer c
                where phone_lookup_hmac is null
                  and not exists (select 1 from customers.membership m where m.customer_id = c.id)
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer where phone_lookup_hmac is null", Integer.class)).isEqualTo(2);

        String code = registration.register(CODE, "+79990000009", true).access().recoveryCode();
        UUID membership = jdbc.queryForObject("""
                select membership_id from customers.customer_session
                where customer_id = (
                    select customer_id from customers.recovery_code where consumed_at is null
                    order by created_at desc limit 1)
                """, UUID.class);
        CyclicBarrier recoveries = new CyclicBarrier(2);
        ExecutorService recoveryPool = Executors.newFixedThreadPool(2);
        try {
            Future<CustomerSessionService.RecoveryResult> left = recoveryPool.submit(() -> {
                recoveries.await();
                return sessions.recover(code, "203.0.113.8");
            });
            Future<CustomerSessionService.RecoveryResult> right = recoveryPool.submit(() -> {
                recoveries.await();
                return sessions.recover(code, "203.0.113.9");
            });
            int restored = (left.get().restored() ? 1 : 0) + (right.get().restored() ? 1 : 0);
            assertThat(restored).isEqualTo(1);
        } finally {
            recoveryPool.shutdownNow();
        }
        assertThat(jdbc.queryForObject(
                "select count(distinct membership_id) from customers.customer_session where membership_id = ?",
                Integer.class, membership)).isEqualTo(1);
        assertThat(seed.effects().account()).isEqualTo(0);
    }

    @Test
    void anonymizedCustomerCannotRefreshASession() {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Архив");
        enroll(shop.organizationId());
        CustomerRegistrationService.RegistrationResult created = registration.register(CODE, "+79990000077", true);
        UUID customer = jdbc.queryForObject(
                "select customer_id from customers.unverified_contact_claim", UUID.class);
        seed.anonymize(new WebCardSeed.Shop(
                shop.organizationId(), shop.staffId(), customer, shop.membershipId(), shop.locationId(), shop.contactEmail()));
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                where customer_id = ?
                """, customer);
        assertThat(sessions.open(created.access().sessionToken(), created.access().deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
    }

    @Test
    void manifestIconsAndWorkerExposeNoCustomerData() throws Exception {
        MvcResult manifest = mvc.perform(get("/manifest.webmanifest"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("max-age")))
                .andReturn();
        String body = manifest.getResponse().getContentAsString();
        assertThat(body).contains("\"start_url\":\"/card\"").contains("\"display\":\"standalone\"")
                .contains("#F0EDE6").contains("#272622").contains("192x192").contains("512x512").contains("maskable");
        assertThat(body).doesNotContain("phone").doesNotContain("recovery").doesNotContain("session");
        byte[] icon = mvc.perform(get("/icons/icon-192.png")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("image/png")))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(icon[16] & 0xff).isZero();
        assertThat(((icon[16] & 0xff) << 24) | ((icon[17] & 0xff) << 16) | ((icon[18] & 0xff) << 8) | (icon[19] & 0xff))
                .isEqualTo(192);
        byte[] large = mvc.perform(get("/icons/icon-512.png")).andReturn().getResponse().getContentAsByteArray();
        assertThat(((large[16] & 0xff) << 24) | ((large[17] & 0xff) << 16) | ((large[18] & 0xff) << 8) | (large[19] & 0xff))
                .isEqualTo(512);
        String worker = mvc.perform(get("/sw.js")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(worker).contains("/manifest.webmanifest").doesNotContain("\"/card\"");
        mvc.perform(get("/card")).andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("data-phase=\"ready\""))));
    }

    private MvcResult submitJoin(String code, String phone, boolean consent, String ip) throws Exception {
        MvcResult form = mvc.perform(get("/join/" + code).with(remote(ip))).andReturn();
        var request = post("/join/" + code).with(remote(ip)).param("phone", phone);
        if (consent) {
            request.param("accepted", "true");
        }
        if (form.getResponse().getStatus() == 200) {
            request.with(csrf(form));
        }
        return mvc.perform(request).andReturn();
    }

    private void enroll(UUID organizationId) {
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, organizationId, CODE);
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

    private static String recoveryCode(String html) {
        Matcher matcher = RECOVERY.matcher(html);
        if (!matcher.find()) {
            throw new AssertionError("recovery code missing");
        }
        return matcher.group(1);
    }

    private int countCustomers() {
        return jdbc.queryForObject("select count(*) from customers.customer", Integer.class);
    }

    private CustomerSessionService.OpenResult refresh(CyclicBarrier barrier, String device) throws Exception {
        barrier.await();
        return sessions.open(null, device, true);
    }
}
