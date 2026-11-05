package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.customer.CustomerProperties;
import dev.loyalty.platform.customerqr.StaffScannerProperties;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
import dev.loyalty.platform.staffbrowser.StaffBrowserProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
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
        "loyalty.customer.registration.sms-otp.enabled=false",
        "loyalty.customer.qr.enabled=true",
        "loyalty.customer.qr.min-interval=PT0S",
        "loyalty.customer.qr.max-per-window=100",
        "loyalty.staff.qr-scan.enabled=true",
        "loyalty.staff.browser.enabled=true",
        "loyalty.staff.browser.cookie-secure=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class StaffBrowserIT {

    private static final String PASSWORD = "correct-horse-battery";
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
    PasswordEncoder encoder;

    @Autowired
    StaffBrowserCookies cookies;

    @Autowired
    StaffBrowserProperties browser;

    @Autowired
    StaffScannerProperties scanner;

    @Autowired
    CustomerProperties customers;

    @Autowired
    CustomerCookies customerCookies;

    @AfterEach
    void clear() {
        browser.setEnabled(true);
        browser.setIdleTimeout(Duration.ofMinutes(30));
        scanner.getQrScan().setEnabled(true);
        customers.getQr().setEnabled(true);
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void baristaLogsInThroughTheBrowserAndScansTheCustomerQrOnce() throws Exception {
        assertThat(jdbc.queryForObject("select version()", String.class)).contains("PostgreSQL 17");
        assertThat(jdbc.queryForList("""
                select column_name from information_schema.columns
                where table_schema = 'identity' and table_name = 'staff_browser_session'
                """, String.class)).doesNotContain("password", "password_hash", "token", "access_token");
        assertThat(jdbc.queryForList("""
                select conname || ':' || confdeltype::text
                from pg_constraint
                where conrelid = 'identity.staff_browser_session'::regclass and contype = 'f'
                order by conname
                """, String.class)).containsExactly(
                "fk_staff_browser_owner:a",
                "staff_browser_session_selected_location_id_fkey:a",
                "staff_browser_session_staff_user_id_fkey:a");
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        String username = username(shop);
        password(shop, PASSWORD);
        assign(shop, shop.locationId());
        Joined joined = register(shop, "+79991110001");
        WebCardSeed.Effects before = seed.effects();

        MvcResult form = loginPage();
        MvcResult loggedIn = submit(form, username, PASSWORD);
        assertThat(loggedIn.getResponse().getStatus()).isEqualTo(302);
        assertThat(loggedIn.getResponse().getRedirectedUrl()).isEqualTo("/staff/workspace");
        Cookie session = loggedIn.getResponse().getCookie(cookies.sessionName());
        assertThat(session).isNotNull();
        assertThat(session.isHttpOnly()).isTrue();
        assertThat(session.getSecure()).isTrue();
        String setCookie = String.join("\n", loggedIn.getResponse().getHeaders("Set-Cookie"));
        assertThat(setCookie).contains("HttpOnly").contains("Secure").contains("SameSite=Lax").contains("Path=/");
        assertThat(setCookie).doesNotContain("Domain=");
        assertThat(setCookie).doesNotContain(PASSWORD);
        assertThat(loggedIn.getResponse().getContentAsString()).doesNotContain(PASSWORD).doesNotContain(session.getValue());

        MvcResult workspace = mvc.perform(get("/staff/workspace").cookie(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Северная чашка")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Бариста")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Сканировать карту")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Выйти")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Смена активна ещё")))
                .andReturn();
        assertThat(workspace.getResponse().getContentAsString()).doesNotContain(session.getValue()).doesNotContain(PASSWORD);
        assertThat(workspace.getResponse().getContentAsString()).doesNotContain("+79991110001").doesNotContain("СекретноеИмяКлиента");

        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("csrf-token")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Включить камеру")))
                .andReturn();
        assertThat(scanner.getResponse().getContentAsString()).doesNotContain(session.getValue());
        String script = mvc.perform(get("/assets/staff-qr.js")).andReturn().getResponse().getContentAsString();
        assertThat(script).contains("/staff/qr/scan").doesNotContain("/staff/qr/verify");
        assertThat(script).doesNotContain("localStorage").doesNotContain("\"Authorization\"").doesNotContain("'Authorization'");
        assertThat(script).contains("purchase-key:").contains("sessionStorage.getItem(storageKey(id))");

        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andExpect(status().isOk()).andReturn();
        String payload = issue(joined.session(), card);
        String denied = mvc.perform(post("/staff/qr/scan")
                        .cookie(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andReturn().getResponse().getContentAsString();
        assertThat(denied).contains("ACCESS_DENIED");
        assertThat(consumed()).isZero();

        MvcResult successResult = mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andReturn();
        Cookie rewritten = successResult.getResponse().getCookie("staff-csrf");
        if (rewritten != null) {
            assertThat(rewritten.getValue()).isEqualTo(csrfValue(scanner));
        }
        String success = successResult.getResponse().getContentAsString();
        UUID membership = jdbc.queryForObject(
                "select membership_id from customers.customer_qr_presentation where consumed_at is not null", UUID.class);
        assertThat(success).contains("\"identified\":true").contains(membership.toString()).contains("Северная чашка");
        assertThat(success).doesNotContain("purchaseAuthorizationId");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.purchase_authorization where organization_id = ?",
                Integer.class, shop.organizationId())).isZero();
        assertThat(success).doesNotContain(payload).doesNotContain(PASSWORD).doesNotContain(session.getValue());
        assertThat(success).doesNotContain("+79991110001").doesNotContain("СекретноеИмяКлиента");

        String again = mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andReturn().getResponse().getContentAsString();
        assertThat(again).contains("QR_CONSUMED");
        assertThat(consumed()).isEqualTo(1);
        assertThat(seed.effects()).isEqualTo(before);

        mvc.perform(post("/staff/logout").cookie(session).with(csrf(scanner)))
                .andExpect(status().isFound());
        mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/staff/workspace").cookie(session).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + session.getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginRefusesBadCredentialsWithoutEnumerationAndKeepsTheBearerApi() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        String username = username(shop);
        password(shop, PASSWORD);
        assign(shop, shop.locationId());
        MvcResult form = loginPage();

        MvcResult unknown = submit(form, "missing-person", PASSWORD);
        MvcResult bad = submit(form, username, "wrong-password-value");
        jdbc.update("update identity.staff_user set status = 'DISABLED' where id = ?", shop.staffId());
        MvcResult disabled = submit(form, username, PASSWORD);
        jdbc.update("update identity.staff_user set status = 'ACTIVE' where id = ?", shop.staffId());
        UUID plain = staff("plain-staff-user", PASSWORD);
        MvcResult noRole = submit(form, "plain-staff-user", PASSWORD);
        for (MvcResult result : new MvcResult[] {unknown, bad, disabled, noRole}) {
            assertThat(result.getResponse().getStatus()).isEqualTo(401);
            String html = result.getResponse().getContentAsString();
            assertThat(html).contains("Не удалось войти");
            assertThat(html).doesNotContain(PASSWORD).doesNotContain("DISABLED").doesNotContain("BARISTA");
            assertThat(html).doesNotContain("Invalid credentials").doesNotContain("plain-staff-user");
            assertThat(result.getResponse().getCookie(cookies.sessionName())).isNull();
        }
        String api = mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"plain-staff-user\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(api).contains("accessToken").doesNotContain(PASSWORD);
        assertThat(liveSessions(plain)).isEqualTo(1);
        assertThat(liveSessions(shop.staffId())).isZero();

        Joined joined = register(shop, "+79991110002");
        mvc.perform(post("/staff/login")
                        .param("username", username)
                        .param("password", joined.recovery())
                        .with(csrf(form)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/staff/workspace").cookie(joined.session()).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/card").cookie(sessionAfter(form, username, PASSWORD)))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("СекретноеИмяКлиента"))));
    }

    @Test
    void loginIsRateLimitedAndRejectsCsrfAndSessionFixation() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        String username = username(shop);
        password(shop, PASSWORD);
        assign(shop, shop.locationId());
        MvcResult form = loginPage();
        mvc.perform(post("/staff/login").param("username", username).param("password", PASSWORD))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject(
                "select failed_login_count from identity.staff_user where id = ?", Integer.class, shop.staffId())).isZero();

        for (int attempt = 0; attempt < 5; attempt++) {
            MvcResult failed = submit(form, username, "wrong-password-value");
            assertThat(failed.getResponse().getStatus()).isEqualTo(401);
            assertThat(failed.getResponse().getContentAsString()).contains("Не удалось войти");
        }
        assertThat(jdbc.queryForObject(
                "select locked_until is not null from identity.staff_user where id = ?", Boolean.class, shop.staffId())).isTrue();
        MvcResult locked = submit(form, username, PASSWORD);
        assertThat(locked.getResponse().getStatus()).isEqualTo(401);
        assertThat(locked.getResponse().getCookie(cookies.sessionName())).isNull();
        for (int attempt = 0; attempt < 6; attempt++) {
            assertThat(submit(form, "nobody-known-here", PASSWORD).getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from identity.staff_user where username_normalized = 'nobody-known-here'", Integer.class)).isZero();

        jdbc.update("""
                update identity.staff_user
                set failed_login_count = 0, locked_until = null
                where id = ?
                """, shop.staffId());
        String planted = OpaqueTokens.generate();
        UUID attacker = staff("attacker-account", "another-horse-battery");
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, attacker, OpaqueTokens.sha256(planted).orElseThrow());
        MvcResult rotated = submit(form, username, PASSWORD, new Cookie(cookies.sessionName(), planted));
        Cookie replacement = rotated.getResponse().getCookie(cookies.sessionName());
        assertThat(rotated.getResponse().getStatus()).isEqualTo(302);
        assertThat(replacement.getValue()).isNotEqualTo(planted);
        assertThat(jdbc.queryForObject(
                "select revoked_at is not null from identity.staff_session where token_sha256 = ?",
                Boolean.class, OpaqueTokens.sha256(planted).orElseThrow())).isTrue();
        assertThat(jdbc.queryForObject(
                "select staff_user_id from identity.staff_session where token_sha256 = ?",
                UUID.class, OpaqueTokens.sha256(replacement.getValue()).orElseThrow())).isEqualTo(shop.staffId());
        String audit = jdbc.queryForObject(
                "select coalesce(string_agg(metadata::text, ''), '') from infrastructure.audit_event", String.class);
        assertThat(audit).doesNotContain(PASSWORD).doesNotContain(planted);
    }

    @Test
    void browserSessionExpiresOnIdleLogoutAndRevocation() throws Exception {
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        String username = username(shop);
        Cookie session = sessionAfter(loginPage(), username, PASSWORD);
        mvc.perform(get("/staff/workspace").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/staff/workspace").cookie(new Cookie(cookies.sessionName(), OpaqueTokens.generate()))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/staff/workspace").accept(MediaType.TEXT_HTML))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/staff/login"));

        jdbc.update("""
                update identity.staff_browser_session
                set created_at = clock_timestamp() - interval '40 minutes',
                    last_activity_at = clock_timestamp() - interval '31 minutes'
                where staff_user_id = ?
                """, shop.staffId());
        mvc.perform(get("/staff/workspace").cookie(session).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject(
                "select revoked_at is not null from identity.staff_session where staff_user_id = ?",
                Boolean.class, shop.staffId())).isTrue();

        Cookie again = sessionAfter(loginPage(), username, PASSWORD);
        jdbc.update("""
                update identity.staff_session
                set created_at = clock_timestamp() - interval '2 hours',
                    expires_at = clock_timestamp() - interval '1 second'
                where staff_user_id = ? and revoked_at is null
                """, shop.staffId());
        mvc.perform(get("/staff/workspace").cookie(again).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void locationChoiceCannotLeaveAssignedPlaces() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Effects before = seed.effects();
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Северная чашка");
        WebCardSeed.Shop other = seed.shop(UUID.randomUUID(), UUID.randomUUID(), "Чужая чашка");
        password(shop, PASSWORD);
        assign(shop, shop.locationId());
        UUID second = location(shop, "Южная");
        assignOnly(shop, second);
        Cookie session = sessionAfter(loginPage(), username(shop), PASSWORD);
        MvcResult workspace = mvc.perform(get("/staff/workspace").cookie(session))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Южная")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Shop")))
                .andReturn();
        assertThat(workspace.getResponse().getContentAsString()).doesNotContain("Чужая чашка");

        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", other.locationId().toString())
                        .with(csrf(workspace)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Эта точка недоступна.")));
        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", second.toString())
                        .with(csrf(workspace)))
                .andExpect(status().isFound());
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(second);

        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Южная")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("id=\"qr-location\""))))
                .andReturn();
        Joined joined = register(shop, "+79991110003");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        String payload = issue(joined.session(), card);
        assertThat(scan(session, scanner, payload, other.locationId())).contains("ACCESS_DENIED");
        assertThat(consumed()).isZero();
        assertThat(scan(session, scanner, payload, null)).contains("\"identified\":true");
        assertThat(jdbc.queryForObject(
                "select consumed_at_location_id from customers.customer_qr_presentation where consumed_at is not null",
                UUID.class)).isEqualTo(second);

        String blocked = issue(joined.session(), card);
        jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp()
                where id = ?
                """, second);
        assertThat(scan(session, scanner, blocked, second)).contains("LOCATION_REQUIRED");
        assertThat(scan(session, scanner, blocked, shop.locationId())).contains("LOCATION_REQUIRED");
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where token_hash = ? and consumed_at is null",
                Integer.class, dev.loyalty.platform.customerqr.QrPayload.parse(blocked).orElseThrow().hash())).isEqualTo(1);

        MvcResult stale = mvc.perform(get("/staff/workspace").cookie(session))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Прежняя точка недоступна")))
                .andReturn();
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(second);
        assertThat(scan(session, scanner, blocked, shop.locationId())).contains("LOCATION_REQUIRED");
        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", shop.locationId().toString())
                        .with(csrf(stale)))
                .andExpect(status().isFound());
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(shop.locationId());
        assertThat(scan(session, scanner, blocked, shop.locationId())).contains("\"identified\":true");
        assertThat(jdbc.queryForObject(
                "select consumed_at_location_id from customers.customer_qr_presentation where consumed_at is not null order by consumed_at desc limit 1",
                UUID.class)).isEqualTo(shop.locationId());

        String next = issue(joined.session(), card);
        jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where staff_user_id = ? and location_id = ?
                """, shop.staffId(), shop.locationId());
        assertThat(scan(session, scanner, next, shop.locationId())).contains("LOCATION_REQUIRED");
        mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(shop.locationId());
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where token_hash = ? and consumed_at is null",
                Integer.class, dev.loyalty.platform.customerqr.QrPayload.parse(next).orElseThrow().hash())).isEqualTo(1);
        jdbc.update("""
                update organizations.organization set approval_status = 'SUSPENDED', updated_at = clock_timestamp()
                where id = ?
                """, shop.organizationId());
        mvc.perform(get("/staff/workspace").cookie(session).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(shop.locationId());
        assertThat(seed.effects()).isEqualTo(before);
    }

    @Test
    void bearerVerifyStaysAvailableAndBrowserFlagClosesOnlyTheBrowser() throws Exception {
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        String username = username(shop);
        String api = mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = api.replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
        Joined joined = register(shop, "+79991110004");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        String payload = issue(joined.session(), card);
        String verified = mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(verified).contains("\"identified\":true");
        mvc.perform(post("/staff/qr/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, shop.locationId())))
                .andExpect(status().isUnauthorized());
        MvcResult scanner = mvc.perform(get("/staff/qr").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();

        browser.setEnabled(false);
        mvc.perform(get("/staff/login")).andExpect(status().isNotFound())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("BROWSER_DISABLED")));
        mvc.perform(get("/staff/workspace")).andExpect(status().isNotFound());
        mvc.perform(post("/staff/qr/scan")
                        .cookie(csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("lq1.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", shop.locationId())))
                .andExpect(status().isNotFound());
        String second = issue(joined.session(), card);
        assertThat(mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(second, shop.locationId())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).contains("\"identified\":true");
    }

    @Test
    void scannerUsesTheLocationSavedOnTheBrowserSession() throws Exception {
        WebCardSeed seed = new WebCardSeed(jdbc);
        WebCardSeed.Effects before = seed.effects();
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Чужая чашка");
        jdbc.update("update organizations.location set name = 'Alpha' where id = ?", shop.locationId());
        UUID zulu = location(shop, "Zulu");
        assignOnly(shop, zulu);
        Cookie session = sessionAfter(loginPage(), username(shop), PASSWORD);
        MvcResult unselected = mvc.perform(get("/staff/qr").cookie(session))
                .andExpect(status().isOk())
                .andReturn();
        String unselectedHtml = unselected.getResponse().getContentAsString();
        assertThat(unselectedHtml).contains("Выберите точку").doesNotContain("id=\"qr-submit\"").doesNotContain("Alpha").doesNotContain("Zulu");
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isNull();
        Joined joined = register(shop, "+79991110021");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        String waiting = issue(joined.session(), card);
        assertThat(scan(session, unselected, waiting, null)).contains("LOCATION_REQUIRED");
        assertThat(consumedLocation(waiting)).isNull();

        MvcResult workspace = mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk()).andReturn();
        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", zulu.toString())
                        .with(csrf(workspace)))
                .andExpect(status().isFound());
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session).param("locationId", shop.locationId().toString()))
                .andExpect(status().isOk())
                .andReturn();
        String html = scanner.getResponse().getContentAsString();
        assertThat(html).contains("Zulu").doesNotContain("Alpha").doesNotContain("id=\"qr-location\"");
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(zulu);

        String first = issue(joined.session(), card);
        assertThat(scan(session, scanner, first, null)).contains("\"identified\":true");
        assertThat(consumedLocation(first)).isEqualTo(zulu);
        assertThat(scan(session, scanner, first, null)).contains("QR_CONSUMED");
        assertThat(consumedLocation(first)).isEqualTo(zulu);

        String bearerPayload = issue(joined.session(), card);
        String token = mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username(shop) + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
        assertThat(mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(bearerPayload, shop.locationId())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).contains("\"identified\":true");
        assertThat(consumedLocation(bearerPayload)).isEqualTo(shop.locationId());
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(zulu);

        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", shop.locationId().toString())
                        .with(csrf(workspace)))
                .andExpect(status().isFound());
        String switched = issue(joined.session(), card);
        assertThat(scan(session, scanner, switched, null)).contains("\"identified\":true");
        assertThat(consumedLocation(switched)).isEqualTo(shop.locationId());

        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", zulu.toString())
                        .with(csrf(workspace)))
                .andExpect(status().isFound());
        String spoofed = issue(joined.session(), card);
        assertThat(scan(session, scanner, spoofed, shop.locationId())).contains("ACCESS_DENIED");
        assertThat(scan(session, scanner, spoofed, other.locationId())).contains("ACCESS_DENIED");
        assertThat(consumedLocation(spoofed)).isNull();
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(zulu);

        jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp()
                where id = ?
                """, zulu);
        assertThat(scan(session, scanner, spoofed, null)).contains("LOCATION_REQUIRED");
        jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ACTIVE', archived_at = null, updated_at = clock_timestamp()
                where id = ?
                """, zulu);
        jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where staff_user_id = ? and location_id = ?
                """, shop.staffId(), zulu);
        assertThat(scan(session, scanner, spoofed, null)).contains("LOCATION_REQUIRED");
        jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where staff_user_id = ? and role = 'BARISTA'
                """, shop.staffId());
        assertThat(scan(session, scanner, spoofed, null)).contains("UNAUTHENTICATED");
        mvc.perform(get("/staff/workspace").cookie(session).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        assertThat(consumedLocation(spoofed)).isNull();

        WebCardSeed.Shop single = preparedShop("Одна точка");
        Cookie singleSession = sessionAfter(loginPage(), username(single), PASSWORD);
        MvcResult singleScanner = mvc.perform(get("/staff/qr").cookie(singleSession))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Shop")))
                .andReturn();
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, single.staffId())).isEqualTo(single.locationId());
        Joined singleCustomer = register(single, "+79991110022");
        MvcResult singleCard = mvc.perform(get("/card").cookie(singleCustomer.session(), singleCustomer.device())).andReturn();
        String singlePayload = issue(singleCustomer.session(), singleCard);
        assertThat(scan(singleSession, singleScanner, singlePayload, null)).contains("\"identified\":true");
        assertThat(consumedLocation(singlePayload)).isEqualTo(single.locationId());
        assertThat(seed.effects()).isEqualTo(before);
    }

    @Test
    void passwordResetRefusesSharedAndPrivilegedAccounts() throws Exception {
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Другая чашка");
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, other.organizationId(), shop.staffId());
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, other.organizationId(), shop.staffId(), other.locationId());
        Cookie session = sessionAfter(loginPage(), username(shop), PASSWORD);
        jdbc.update("""
                update identity.staff_browser_session set selected_location_id = ? where staff_user_id = ?
                """, shop.locationId(), shop.staffId());
        String hash = hashOf(shop.staffId());
        GrantedAdmin adminA = adminOf(shop);
        GrantedAdmin adminB = adminOf(other);
        java.time.OffsetDateTime activity = browserActivity(shop.staffId());
        assertThat(reset(adminA, shop, shop.staffId(), "shared-horse-aaa").getResponse().getStatus()).isEqualTo(403);
        assertThat(reset(adminB, other, shop.staffId(), "shared-horse-bbb").getResponse().getStatus()).isEqualTo(403);
        unchanged(shop.staffId(), hash, activity);
        mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk());

        jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ?
                """, other.organizationId(), shop.staffId());
        activity = browserActivity(shop.staffId());
        assertThat(reset(adminA, shop, shop.staffId(), "shared-horse-ccc").getResponse().getStatus()).isEqualTo(403);
        unchanged(shop.staffId(), hash, activity);

        jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ?
                """, other.organizationId(), shop.staffId());
        MvcResult allowed = reset(adminA, shop, shop.staffId(), "exclusive-horse-1");
        assertThat(allowed.getResponse().getStatus()).isEqualTo(204);
        assertThat(allowed.getResponse().getContentAsString()).doesNotContain("exclusive-horse-1");
        assertThat(hashOf(shop.staffId())).startsWith("{bcrypt-sha256-v1}").isNotEqualTo(hash).doesNotContain("exclusive-horse-1");
        assertThat(liveSessions(shop.staffId())).isZero();
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, shop.staffId())).isEqualTo(shop.locationId());
        assertThat(submit(loginPage(), username(shop), PASSWORD).getResponse().getStatus()).isEqualTo(401);
        assertThat(submit(loginPage(), username(shop), "exclusive-horse-1").getResponse().getStatus()).isEqualTo(302);

        WebCardSeed.Shop privileged = preparedShop("Платформа");
        Cookie privilegedSession = sessionAfter(loginPage(), username(privileged), PASSWORD);
        jdbc.update("""
                insert into identity.platform_role (staff_user_id, role, status)
                values (?, 'PLATFORM_ADMIN', 'ACTIVE')
                """, privileged.staffId());
        String privilegedHash = hashOf(privileged.staffId());
        GrantedAdmin platformAdmin = adminOf(privileged);
        assertThat(reset(platformAdmin, privileged, privileged.staffId(), "platform-horse-1").getResponse().getStatus()).isEqualTo(403);
        assertThat(hashOf(privileged.staffId())).isEqualTo(privilegedHash);
        assertThat(liveSessions(privileged.staffId())).isEqualTo(1);
        mvc.perform(get("/staff/workspace").cookie(privilegedSession)).andExpect(status().isOk());

        UUID stranger = staff("stranger-account", PASSWORD);
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, stranger, OpaqueTokens.sha256(OpaqueTokens.generate()).orElseThrow());
        String strangerHash = hashOf(stranger);
        assertThat(reset(adminA, shop, stranger, "stranger-horse-1").getResponse().getStatus()).isEqualTo(404);
        assertThat(hashOf(stranger)).isEqualTo(strangerHash);
        assertThat(liveSessions(stranger)).isEqualTo(1);

        WebCardSeed.Shop granted = preparedShop("Грант");
        Cookie grantedSession = sessionAfter(loginPage(), username(granted), PASSWORD);
        String grantedHash = hashOf(granted.staffId());
        GrantedAdmin grantAdmin = adminOf(granted);
        assertThat(reset(new GrantedAdmin(grantAdmin.token(), null), granted, granted.staffId(), "grant-horse-1111")
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(reset(new GrantedAdmin(grantAdmin.token(), "not-a-real-grant"), granted, granted.staffId(), "grant-horse-2222")
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(hashOf(granted.staffId())).isEqualTo(grantedHash);
        assertThat(liveSessions(granted.staffId())).isEqualTo(1);
        mvc.perform(get("/staff/workspace").cookie(grantedSession)).andExpect(status().isOk());
    }

    @Test
    void passwordResetSeesARoleCommittedBeforeTheUserLockIsReleased() throws Exception {
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Другая чашка");
        Cookie session = sessionAfter(loginPage(), username(shop), PASSWORD);
        GrantedAdmin admin = adminOf(shop);
        String hash = hashOf(shop.staffId());
        try (java.sql.Connection connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (java.sql.PreparedStatement locked = connection.prepareStatement(
                    "select id from identity.staff_user where id = ? for update")) {
                locked.setObject(1, shop.staffId());
                try (java.sql.ResultSet rows = locked.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                java.util.concurrent.Future<MvcResult> pending = executor.submit(
                        () -> reset(admin, shop, shop.staffId(), "race-horse-1111"));
                long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
                while (System.nanoTime() < deadline && staffUserWaiters() == 0) {
                    Thread.sleep(50);
                }
                assertThat(staffUserWaiters()).isPositive();
                try (java.sql.PreparedStatement role = connection.prepareStatement("""
                        insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                        values (?, ?, 'BARISTA', 'ACTIVE')
                        """)) {
                    role.setObject(1, other.organizationId());
                    role.setObject(2, shop.staffId());
                    assertThat(role.executeUpdate()).isEqualTo(1);
                }
                connection.commit();
                MvcResult result = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(403);
                assertThat(result.getResponse().getContentAsString()).contains("ACCESS_DENIED");
            } finally {
                executor.shutdownNow();
            }
        }
        assertThat(hashOf(shop.staffId())).isEqualTo(hash);
        assertThat(liveSessions(shop.staffId())).isEqualTo(1);
        mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk());
    }

    @Test
    void acceptWaitsForTheStaffUserBeforeWritingTheRole() throws Exception {
        WebCardSeed.Shop home = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Другая чашка");
        String inviteToken = invite(other, other.staffId(), other.locationId());
        String bearer = bearer(home);
        try (java.sql.Connection connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            lockStaffUser(connection, home.staffId());
            java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                java.util.concurrent.Future<MvcResult> pending = executor.submit(() -> accept(bearer, inviteToken));
                waitForStaffUser();
                assertThat(activeRoles(other.organizationId(), home.staffId())).isZero();
                assertThat(invitationStatus(inviteToken)).isEqualTo("PENDING");
                connection.rollback();
                MvcResult accepted = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(accepted.getResponse().getStatus()).isEqualTo(200);
                assertThat(accepted.getResponse().getContentAsString()).doesNotContain("deadlock");
            } finally {
                executor.shutdownNow();
            }
        }
        assertThat(activeRoles(other.organizationId(), home.staffId())).isEqualTo(1);
        assertThat(activeAssignments(other.organizationId(), home.staffId())).isEqualTo(1);
        assertThat(invitationStatus(inviteToken)).isEqualTo("ACCEPTED");
    }

    @Test
    void invitationCommittedBeforeResetKeepsThePassword() throws Exception {
        WebCardSeed.Shop home = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Другая чашка");
        Cookie session = sessionAfter(loginPage(), username(home), PASSWORD);
        GrantedAdmin admin = adminOf(home);
        String inviteToken = invite(other, other.staffId(), other.locationId());
        String hash = hashOf(home.staffId());
        MvcResult denied = reset(new GrantedAdmin(admin.token(), null), home, home.staffId(), "grant-still-required");
        assertThat(denied.getResponse().getStatus()).isEqualTo(403);
        assertThat(denied.getResponse().getContentAsString()).contains("MFA_REQUIRED");
        assertThat(hashOf(home.staffId())).isEqualTo(hash);
        try (java.sql.Connection connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            lockStaffUser(connection, home.staffId());
            java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                java.util.concurrent.Future<MvcResult> pending = executor.submit(
                        () -> reset(admin, home, home.staffId(), "shared-after-invite"));
                waitForStaffUser();
                try (java.sql.PreparedStatement role = connection.prepareStatement("""
                        insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                        values (?, ?, 'BARISTA', 'ACTIVE')
                        """)) {
                    role.setObject(1, other.organizationId());
                    role.setObject(2, home.staffId());
                    assertThat(role.executeUpdate()).isEqualTo(1);
                }
                try (java.sql.PreparedStatement assignment = connection.prepareStatement("""
                        insert into organizations.location_assignment
                            (organization_id, staff_user_id, location_id, role, status)
                        values (?, ?, ?, 'BARISTA', 'ACTIVE')
                        """)) {
                    assignment.setObject(1, other.organizationId());
                    assignment.setObject(2, home.staffId());
                    assignment.setObject(3, other.locationId());
                    assertThat(assignment.executeUpdate()).isEqualTo(1);
                }
                try (java.sql.PreparedStatement invitation = connection.prepareStatement("""
                        update organizations.invitation
                        set status = 'ACCEPTED', accepted_by_user_id = ?, accepted_at = clock_timestamp()
                        where token_sha256 = ? and status = 'PENDING'
                        """)) {
                    invitation.setObject(1, home.staffId());
                    invitation.setBytes(2, OpaqueTokens.sha256(inviteToken).orElseThrow());
                    assertThat(invitation.executeUpdate()).isEqualTo(1);
                }
                connection.commit();
                MvcResult result = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(403);
                assertThat(result.getResponse().getContentAsString()).contains("ACCESS_DENIED").doesNotContain("SERVICE_UNAVAILABLE");
            } finally {
                executor.shutdownNow();
            }
        }
        assertThat(hashOf(home.staffId())).isEqualTo(hash);
        assertThat(liveSessions(home.staffId())).isEqualTo(1);
        assertThat(invitationStatus(inviteToken)).isEqualTo("ACCEPTED");
        mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk());
    }

    @Test
    void resetCommitsBeforeTheWaitingInvitation() throws Exception {
        WebCardSeed.Shop home = preparedShop("Северная чашка");
        WebCardSeed.Shop other = preparedShop("Другая чашка");
        GrantedAdmin admin = adminOf(home);
        String inviteToken = invite(other, other.staffId(), other.locationId());
        String bearer = bearer(home);
        String hash = hashOf(home.staffId());
        try (java.sql.Connection connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (java.sql.PreparedStatement locked = connection.prepareStatement("""
                    select id from organizations.location where id = ? for update
                    """)) {
                locked.setObject(1, other.locationId());
                try (java.sql.ResultSet rows = locked.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                java.util.concurrent.Future<MvcResult> pending = executor.submit(() -> accept(bearer, inviteToken));
                waitForLocation();
                assertThat(activeRoles(other.organizationId(), home.staffId())).isZero();
                assertThat(invitationStatus(inviteToken)).isEqualTo("PENDING");
                MvcResult reset = reset(admin, home, home.staffId(), "reset-before-invite");
                assertThat(reset.getResponse().getStatus()).isEqualTo(204);
                connection.commit();
                MvcResult accepted = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(accepted.getResponse().getStatus()).isEqualTo(200);
                assertThat(accepted.getResponse().getContentAsString()).doesNotContain("deadlock").doesNotContain("SERVICE_UNAVAILABLE");
            } finally {
                executor.shutdownNow();
            }
        }
        assertThat(hashOf(home.staffId())).isNotEqualTo(hash).startsWith("{bcrypt-sha256-v1}").doesNotContain("reset-before-invite");
        assertThat(liveSessions(home.staffId())).isZero();
        assertThat(activeRoles(other.organizationId(), home.staffId())).isEqualTo(1);
        assertThat(activeAssignments(other.organizationId(), home.staffId())).isEqualTo(1);
        assertThat(invitationStatus(inviteToken)).isEqualTo("ACCEPTED");
    }

    @Test
    void organizationAdminCanReplaceAPasswordWithoutReturningIt() throws Exception {
        WebCardSeed.Shop shop = preparedShop("Северная чашка");
        Cookie session = sessionAfter(loginPage(), username(shop), PASSWORD);
        UUID admin = staff("org-admin-user", "admin-horse-battery");
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'ADMIN', 'ACTIVE')
                """, shop.organizationId(), admin);
        String adminToken = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, admin, OpaqueTokens.sha256(adminToken).orElseThrow());
        UUID adminSession = jdbc.queryForObject(
                "select id from identity.staff_session where staff_user_id = ?", UUID.class, admin);
        String grant = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.admin_grant
                    (staff_session_id, token_sha256, scope_type, organization_id, created_at, expires_at)
                values (?, ?, 'ORGANIZATION', ?, clock_timestamp(), clock_timestamp() + interval '5 minutes')
                """, adminSession, OpaqueTokens.sha256(grant).orElseThrow(), shop.organizationId());
        String replacement = "replacement-horse-1";
        mvc.perform(post("/v1/organizations/" + shop.organizationId() + "/staff/" + shop.staffId() + "/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + replacement + "\"}"))
                .andExpect(status().isUnauthorized());
        String baristaApi = mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username(shop) + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
        mvc.perform(post("/v1/organizations/" + shop.organizationId() + "/staff/" + shop.staffId() + "/password")
                        .header("Authorization", "Bearer " + baristaApi)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + replacement + "\"}"))
                .andExpect(status().isForbidden());
        MvcResult reset = mvc.perform(post("/v1/organizations/" + shop.organizationId() + "/staff/" + shop.staffId() + "/password")
                        .header("Authorization", "Bearer " + adminToken)
                        .header("X-Admin-Grant", grant)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + replacement + "\"}"))
                .andExpect(status().isNoContent())
                .andReturn();
        assertThat(reset.getResponse().getContentAsString()).doesNotContain(replacement).doesNotContain(PASSWORD);
        String metadata = jdbc.queryForObject("""
                select coalesce(string_agg(metadata::text, ''), '')
                from infrastructure.audit_event where action = 'STAFF_PASSWORD_RESET'
                """, String.class);
        assertThat(metadata).doesNotContain(replacement).doesNotContain(PASSWORD);
        String stored = jdbc.queryForObject(
                "select password_hash from identity.staff_user where id = ?", String.class, shop.staffId());
        assertThat(stored).doesNotContain(replacement).startsWith("{bcrypt-sha256-v1}");
        mvc.perform(get("/staff/workspace").cookie(session).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        assertThat(submit(loginPage(), username(shop), PASSWORD).getResponse().getStatus()).isEqualTo(401);
        assertThat(submit(loginPage(), username(shop), replacement).getResponse().getStatus()).isEqualTo(302);
    }

    private WebCardSeed.Shop preparedShop(String name) {
        WebCardSeed.Shop shop = new WebCardSeed(jdbc).shop(UUID.randomUUID(), UUID.randomUUID(), name);
        password(shop, PASSWORD);
        assign(shop, shop.locationId());
        return shop;
    }

    private String username(WebCardSeed.Shop shop) {
        return "b" + shop.staffId().toString().replace("-", "").substring(0, 12);
    }

    private void password(WebCardSeed.Shop shop, String password) {
        jdbc.update("""
                update identity.staff_user set username_normalized = ?, password_hash = ? where id = ?
                """, username(shop), encoder.encode(password), shop.staffId());
    }

    private void assign(WebCardSeed.Shop shop, UUID locationId) {
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                on conflict do nothing
                """, shop.organizationId(), shop.staffId());
        assignOnly(shop, locationId);
    }

    private void assignOnly(WebCardSeed.Shop shop, UUID locationId) {
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, shop.organizationId(), shop.staffId(), locationId);
    }

    private UUID location(WebCardSeed.Shop shop, String name) {
        return jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, ?, 'Street 2', 'ACTIVE')
                returning id
                """, UUID.class, shop.organizationId(), name);
    }

    private UUID staff(String username, String password) {
        return jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, username, encoder.encode(password));
    }

    private UUID consumedLocation(String payload) {
        return jdbc.queryForObject(
                "select consumed_at_location_id from customers.customer_qr_presentation where token_hash = ?",
                UUID.class, dev.loyalty.platform.customerqr.QrPayload.parse(payload).orElseThrow().hash());
    }

    private String hashOf(UUID staffUserId) {
        return jdbc.queryForObject(
                "select password_hash from identity.staff_user where id = ?", String.class, staffUserId);
    }

    private java.time.OffsetDateTime browserActivity(UUID staffUserId) {
        return jdbc.queryForObject(
                "select last_activity_at from identity.staff_browser_session where staff_user_id = ?",
                java.time.OffsetDateTime.class, staffUserId);
    }

    private void unchanged(UUID staffUserId, String hash, java.time.OffsetDateTime activity) {
        assertThat(hashOf(staffUserId)).isEqualTo(hash);
        assertThat(liveSessions(staffUserId)).isEqualTo(1);
        assertThat(browserActivity(staffUserId)).isEqualTo(activity);
        assertThat(jdbc.queryForObject(
                "select selected_location_id from identity.staff_browser_session where staff_user_id = ?",
                UUID.class, staffUserId)).isNotNull();
    }

    private String invite(WebCardSeed.Shop shop, UUID inviter, UUID locationId) {
        String token = OpaqueTokens.generate();
        jdbc.update("""
                insert into organizations.invitation
                    (organization_id, inviter_user_id, token_sha256, role, location_id, created_at, expires_at)
                values (?, ?, ?, 'BARISTA', ?, now(), now() + interval '1 hour')
                """, shop.organizationId(), inviter, OpaqueTokens.sha256(token).orElseThrow(), locationId);
        return token;
    }

    private String bearer(WebCardSeed.Shop shop) throws Exception {
        return mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username(shop) + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
    }

    private MvcResult accept(String bearer, String inviteToken) throws Exception {
        return mvc.perform(post("/v1/invitations/accept")
                        .header("Authorization", "Bearer " + bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"inviteToken\":\"" + inviteToken + "\"}"))
                .andReturn();
    }

    private String invitationStatus(String inviteToken) {
        return jdbc.queryForObject(
                "select status from organizations.invitation where token_sha256 = ?",
                String.class, OpaqueTokens.sha256(inviteToken).orElseThrow());
    }

    private int activeRoles(UUID organizationId, UUID staffUserId) {
        return jdbc.queryForObject("""
                select count(*) from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and status = 'ACTIVE'
                """, Integer.class, organizationId, staffUserId);
    }

    private int activeAssignments(UUID organizationId, UUID staffUserId) {
        return jdbc.queryForObject("""
                select count(*) from organizations.location_assignment
                where organization_id = ? and staff_user_id = ? and status = 'ACTIVE'
                """, Integer.class, organizationId, staffUserId);
    }

    private static void lockStaffUser(java.sql.Connection connection, UUID staffUserId) throws Exception {
        try (java.sql.PreparedStatement locked = connection.prepareStatement(
                "select id from identity.staff_user where id = ? for update")) {
            locked.setObject(1, staffUserId);
            try (java.sql.ResultSet rows = locked.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    private void waitForStaffUser() throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline && staffUserWaiters() == 0) {
            Thread.sleep(50);
        }
        assertThat(staffUserWaiters()).isPositive();
    }

    private void waitForLocation() throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline && locationWaiters() == 0) {
            Thread.sleep(50);
        }
        assertThat(locationWaiters()).isPositive();
    }

    private int staffUserWaiters() {
        return jdbc.queryForObject("""
                select count(*)
                from pg_locks l
                join pg_stat_activity a on a.pid = l.pid
                where not l.granted and a.query like '%identity.staff_user%'
                """, Integer.class);
    }

    private int locationWaiters() {
        return jdbc.queryForObject("""
                select count(*)
                from pg_locks l
                join pg_stat_activity a on a.pid = l.pid
                where not l.granted and a.query like '%organizations.location%'
                """, Integer.class);
    }

    private GrantedAdmin adminOf(WebCardSeed.Shop shop) {
        UUID admin = staff("admin-" + shop.organizationId().toString().substring(0, 8), "admin-horse-battery");
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'ADMIN', 'ACTIVE')
                """, shop.organizationId(), admin);
        String token = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                """, admin, OpaqueTokens.sha256(token).orElseThrow());
        UUID adminSession = jdbc.queryForObject(
                "select id from identity.staff_session where staff_user_id = ?", UUID.class, admin);
        String grant = OpaqueTokens.generate();
        jdbc.update("""
                insert into identity.admin_grant
                    (staff_session_id, token_sha256, scope_type, organization_id, created_at, expires_at)
                values (?, ?, 'ORGANIZATION', ?, clock_timestamp(), clock_timestamp() + interval '5 minutes')
                """, adminSession, OpaqueTokens.sha256(grant).orElseThrow(), shop.organizationId());
        return new GrantedAdmin(token, grant);
    }

    private MvcResult reset(GrantedAdmin admin, WebCardSeed.Shop shop, UUID staffUserId, String password) throws Exception {
        var request = post("/v1/organizations/" + shop.organizationId() + "/staff/" + staffUserId + "/password")
                .header("Authorization", "Bearer " + admin.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"" + password + "\"}");
        if (admin.grant() != null) {
            request.header("X-Admin-Grant", admin.grant());
        }
        return mvc.perform(request).andReturn();
    }

    private int liveSessions(UUID staffUserId) {
        return jdbc.queryForObject("""
                select count(*) from identity.staff_session
                where staff_user_id = ? and revoked_at is null
                """, Integer.class, staffUserId);
    }

    private int consumed() {
        return jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where consumed_at is not null", Integer.class);
    }

    private MvcResult loginPage() throws Exception {
        return mvc.perform(get("/staff/login")).andExpect(status().isOk()).andReturn();
    }

    private MvcResult submit(MvcResult page, String username, String password, Cookie... extra) throws Exception {
        var request = post("/staff/login")
                .param("username", username)
                .param("password", password)
                .with(csrf(page));
        if (extra.length > 0) {
            request.cookie(extra);
        }
        return mvc.perform(request).andReturn();
    }

    private Cookie sessionAfter(MvcResult page, String username, String password) throws Exception {
        MvcResult loggedIn = submit(page, username, password);
        assertThat(loggedIn.getResponse().getStatus()).isEqualTo(302);
        return loggedIn.getResponse().getCookie(cookies.sessionName());
    }

    private String scan(Cookie session, MvcResult scanner, String payload, UUID locationId) throws Exception {
        String json = locationId == null
                ? "{\"payload\":\"" + payload + "\"}"
                : body(payload, locationId);
        return mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andReturn().getResponse().getContentAsString();
    }

    private Joined register(WebCardSeed.Shop shop, String phone) throws Exception {
        String code = ("cafe-browser-" + shop.organizationId().toString().replace("-", "")).substring(0, 40);
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, shop.organizationId(), code);
        MvcResult form = mvc.perform(get("/join/" + code)).andReturn();
        MvcResult joined = mvc.perform(post("/join/" + code)
                        .param("phone", phone)
                        .param("accepted", "true")
                        .with(customerCsrf(form)))
                .andExpect(status().isOk())
                .andReturn();
        Matcher recovery = RECOVERY.matcher(joined.getResponse().getContentAsString());
        assertThat(recovery.find()).isTrue();
        return new Joined(
                joined.getResponse().getCookie(customerCookies.sessionName()),
                joined.getResponse().getCookie(customerCookies.deviceName()),
                recovery.group(1));
    }

    private String issue(Cookie session, MvcResult page) throws Exception {
        com.google.zxing.NotFoundException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            MvcResult result = mvc.perform(post("/card/qr").cookie(session).with(customerCsrf(page)))
                    .andExpect(status().isOk())
                    .andReturn();
            byte[] png = result.getResponse().getContentAsByteArray();
            java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
            if (image == null) {
                continue;
            }
            try {
                com.google.zxing.BinaryBitmap bitmap = new com.google.zxing.BinaryBitmap(
                        new com.google.zxing.common.HybridBinarizer(
                                new com.google.zxing.client.j2se.BufferedImageLuminanceSource(image)));
                return new com.google.zxing.MultiFormatReader().decode(bitmap, java.util.Map.of(
                        com.google.zxing.DecodeHintType.TRY_HARDER, Boolean.TRUE,
                        com.google.zxing.DecodeHintType.POSSIBLE_FORMATS,
                        java.util.List.of(com.google.zxing.BarcodeFormat.QR_CODE))).getText();
            } catch (com.google.zxing.NotFoundException ex) {
                last = ex;
            }
        }
        if (last != null) {
            throw last;
        }
        throw new AssertionError("QR image was empty");
    }

    private static String body(String payload, UUID locationId) {
        return "{\"payload\":\"" + payload + "\",\"locationId\":\"" + locationId + "\"}";
    }

    private RequestPostProcessor csrf(MvcResult page) {
        return csrf(page, "staff-csrf");
    }

    private RequestPostProcessor customerCsrf(MvcResult page) {
        return csrf(page, "customer-csrf");
    }

    private static String csrfValue(MvcResult page) {
        Matcher matcher = CSRF.matcher(html(page));
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }

    private static Cookie csrfCookie(MvcResult page) {
        Cookie cookie = page.getResponse().getCookie("staff-csrf");
        assertThat(cookie).isNotNull();
        return cookie;
    }

    private static RequestPostProcessor csrf(MvcResult page, String cookieName) {
        String token = csrfValue(page);
        Cookie cookie = page.getResponse().getCookie(cookieName);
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

    private static String html(MvcResult page) {
        try {
            return page.getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException ex) {
            throw new AssertionError(ex);
        }
    }

    private record Joined(Cookie session, Cookie device, String recovery) {
    }

    private record GrantedAdmin(String token, String grant) {
    }
}
