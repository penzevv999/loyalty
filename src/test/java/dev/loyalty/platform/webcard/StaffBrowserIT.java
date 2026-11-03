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
        assertThat(script).doesNotContain("localStorage").doesNotContain("sessionStorage").doesNotContain("Authorization");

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

        Joined joined = register(shop, "+79991110003");
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        String payload = issue(joined.session(), card);
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        String foreign = scan(session, scanner, payload, other.locationId());
        assertThat(foreign).contains("QR_REJECTED");
        assertThat(consumed()).isZero();

        jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp()
                where id = ?
                """, second);
        String archived = scan(session, scanner, payload, second);
        assertThat(archived).contains("QR_REJECTED");
        String own = scan(session, scanner, payload, shop.locationId());
        assertThat(own).contains("\"identified\":true");

        String next = issue(joined.session(), card);
        jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where staff_user_id = ? and location_id = ?
                """, shop.staffId(), shop.locationId());
        assertThat(scan(session, scanner, next, shop.locationId())).contains("QR_REJECTED");
        assertThat(jdbc.queryForObject(
                "select count(*) from customers.customer_qr_presentation where token_hash = ? and consumed_at is null",
                Integer.class, dev.loyalty.platform.customerqr.QrPayload.parse(next).orElseThrow().hash())).isEqualTo(1);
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
        return mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(payload, locationId)))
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
        MvcResult result = mvc.perform(post("/card/qr").cookie(session).with(customerCsrf(page)))
                .andExpect(status().isOk())
                .andReturn();
        byte[] png = result.getResponse().getContentAsByteArray();
        java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
        com.google.zxing.BinaryBitmap bitmap = new com.google.zxing.BinaryBitmap(
                new com.google.zxing.common.HybridBinarizer(new com.google.zxing.client.j2se.BufferedImageLuminanceSource(image)));
        return new com.google.zxing.MultiFormatReader().decode(bitmap).getText();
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
}
