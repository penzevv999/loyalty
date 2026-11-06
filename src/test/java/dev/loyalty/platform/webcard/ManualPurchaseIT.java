package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.purchase.ManualPurchaseService;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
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
        "loyalty.staff.browser.cookie-secure=true",
        "loyalty.purchase.manual.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class ManualPurchaseIT {

    private static final String PASSWORD = "correct-horse-battery";
    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    private static final Pattern RECOVERY = Pattern.compile("data-recovery-code=\"([^\"]+)\"");
    private static final Pattern AUTH = Pattern.compile("\"purchaseAuthorizationId\":\"([^\"]+)\"");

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
    CustomerCookies customerCookies;
    @Autowired
    ManualPurchaseService purchases;

    @Test
    void pointsPurchaseAccruesOnceAndTheCardShowsTheBalance() throws Exception {
        Shop shop = shop("Баллы");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Joined joined = register(shop, "+79990003001");
        Cookie session = login(shop);
        workspace(session);
        String payload = qr(joined);
        WebCardSeed.Effects before = new WebCardSeed(jdbc).effects();
        String scan = scan(session, payload);
        assertThat(scan).contains("\"identified\":true").contains("purchaseAuthorizationId");
        UUID authorization = authorization(scan);
        assertThat(ttlMinutes(authorization)).isEqualTo(5);
        assertThat(authorizations(shop)).isEqualTo(1);

        String first = confirm(session, authorization, "200.00", "points-once");
        assertThat(first).contains("\"programType\":\"POINTS\"")
                .contains("\"pointsEarned\":10")
                .contains("\"grossKopeks\":20000")
                .contains("\"replayed\":false");
        String second = confirm(session, authorization, "200.00", "points-once");
        assertThat(second).contains("\"replayed\":true").contains("\"pointsEarned\":10");
        assertThat(confirm(session, authorization, "201.00", "points-once")).contains("IDEMPOTENCY_CONFLICT");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(ledger(shop)).isPositive();
        assertThat(outbox()).isGreaterThan(before.outbox());
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(balance(shop, joinedMembership(joined), "POINTS")).isEqualTo(10);
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andExpect(status().isOk()).andReturn();
        assertThat(card.getResponse().getContentAsString()).contains("data-points=\"10\"").doesNotContain("+79990003001");
        assertThat(new WebCardSeed(jdbc).effects().operation()).isEqualTo(before.operation() + 1);
    }

    @Test
    void stampPurchaseAppliesTheConfiguredThreshold() throws Exception {
        Shop shop = shop("Штампы");
        program(shop, "STAMPS", WebCardSeed.STAMP_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Joined joined = register(shop, "+79990003002");
        Cookie session = login(shop);
        workspace(session);
        UUID authorization = authorization(scan(session, qr(joined)));
        String body = confirm(session, authorization, "150.50", "stamps-once");
        assertThat(body).contains("\"programType\":\"STAMPS\"").contains("\"stampsEarned\":1");
        assertThat(jdbc.queryForObject("""
                select progress || '/' || threshold
                from loyalty.stamp_cycle
                where organization_id = ? and status = 'OPEN'
                """, String.class, shop.organizationId)).isEqualTo("1/8");
        assertThat(confirm(session, authorization, "150.50", "stamps-once")).contains("\"replayed\":true");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void refusalsLeaveTheAuthorizationAndTheLedgerUntouched() throws Exception {
        Shop shop = shop("Отказы");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        Joined joined = register(shop, "+79990003003");
        Cookie session = login(shop);
        workspace(session);
        UUID authorization = authorization(scan(session, qr(joined)));
        WebCardSeed.Effects before = new WebCardSeed(jdbc).effects();
        assertThat(confirm(session, authorization, "10.00", "no-policy")).contains("POLICY_REQUIRED");
        policy(shop, 1_000, 50_000, 50_000, "1 hour");
        assertThat(confirm(session, authorization, "0", "zero")).contains("VALIDATION_ERROR");
        assertThat(confirm(session, authorization, "20.00", "over-check")).contains("LIMIT_EXCEEDED");
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        assertThat(new WebCardSeed(jdbc).effects()).isEqualTo(before);

        assertThat(confirm(session, authorization, "5.00", "first-ok")).contains("\"replayed\":false");
        Joined second = register(shop, "+79990003004");
        UUID again = authorization(scan(session, qr(second)));
        assertThat(confirm(session, again, "5.00", "too-soon")).contains("LIMIT_EXCEEDED");
        assertThat(authorizationStatus(again)).isEqualTo("ACTIVE");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void dailyLimitsCountOnlyCommittedPurchases() throws Exception {
        Shop shop = shop("Дневные");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 20_000, 15_000, 100_000, "0 seconds");
        Joined first = register(shop, "+79990003005");
        Joined second = register(shop, "+79990003006");
        Cookie session = login(shop);
        workspace(session);
        UUID one = authorization(scan(session, qr(first)));
        assertThat(confirm(session, one, "100.00", "staff-day")).contains("\"replayed\":false");
        UUID two = authorization(scan(session, qr(second)));
        assertThat(confirm(session, two, "100.00", "staff-day-2")).contains("LIMIT_EXCEEDED");
        assertThat(authorizationStatus(two)).isEqualTo("ACTIVE");
        assertThat(operations(shop)).isEqualTo(1);

        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        mvc.perform(post("/staff/purchases/cancel")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authorizationId\":\"" + two + "\"}"))
                .andExpect(status().isOk());
        jdbc.update("""
                update loyalty.manual_purchase_policy
                set max_staff_daily_kopeks = 100000, max_membership_daily_kopeks = 10000
                where organization_id = ?
                """, shop.organizationId);
        UUID sameMember = authorization(scan(session, qr(first)));
        assertThat(confirm(session, sameMember, "100.00", "member-day")).contains("LIMIT_EXCEEDED");
        assertThat(authorizationStatus(sameMember)).isEqualTo("ACTIVE");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void authorizationStaysWithTheSessionAndTheScannedLocation() throws Exception {
        Shop shop = shop("Привязка");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        UUID otherLocation = location(shop, "Другая");
        assign(shop, otherLocation);
        Joined joined = register(shop, "+79990003007");
        Cookie session = login(shop);
        choose(session, shop.locationId);
        UUID authorization = authorization(scan(session, qr(joined)));
        choose(session, otherLocation);
        WebCardSeed.Effects before = new WebCardSeed(jdbc).effects();
        assertThat(confirm(session, authorization, "10.00", "moved")).contains("LOCATION_MISMATCH");
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        assertThat(new WebCardSeed(jdbc).effects()).isEqualTo(before);
        choose(session, shop.locationId);
        assertThat(confirm(session, authorization, "10.00", "moved")).contains("\"replayed\":false");
        assertThat(jdbc.queryForObject(
                "select location_id from loyalty.operation where organization_id = ?",
                UUID.class, shop.organizationId)).isEqualTo(shop.locationId);

        Shop foreign = shop("Чужая");
        program(foreign, "POINTS", WebCardSeed.POINTS_RULES);
        policy(foreign, 100_000, 500_000, 500_000, "0 seconds");
        Cookie foreignSession = login(foreign);
        workspace(foreignSession);
        assertThat(confirm(foreignSession, authorization, "10.00", "foreign")).contains("NOT_FOUND");
        assertThat(operations(foreign)).isZero();

        MvcResult login = mvc.perform(get("/staff/login")).andExpect(status().isOk()).andReturn();
        mvc.perform(post("/staff/purchases")
                        .cookie(joined.session(), csrfCookie(login))
                        .header("X-CSRF-TOKEN", csrfValue(login))
                        .header("Idempotency-Key", "customer-session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(authorization, "10.00")))
                .andExpect(status().isUnauthorized());

        String bearer = bearer(shop);
        String bearerBody = mvc.perform(post("/staff/qr/verify")
                        .header("Authorization", "Bearer " + bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payload\":\"" + qr(register(shop, "+79990003008")) + "\",\"locationId\":\"" + shop.locationId + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(bearerBody).contains("\"identified\":true").doesNotContain("purchaseAuthorizationId");
    }

    @Test
    void cancelAndExpiryRequireANewScan() throws Exception {
        Shop shop = shop("Срок");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Joined joined = register(shop, "+79990003009");
        Cookie session = login(shop);
        workspace(session);
        UUID authorization = authorization(scan(session, qr(joined)));
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andExpect(status().isOk()).andReturn();
        mvc.perform(post("/staff/purchases/cancel")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authorizationId\":\"" + authorization + "\"}"))
                .andExpect(status().isOk());
        assertThat(authorizationStatus(authorization)).isEqualTo("CANCELLED");
        assertThat(confirm(session, authorization, "10.00", "cancelled")).contains("PURCHASE_CLOSED");
        assertThat(operations(shop)).isZero();

        UUID next = authorization(scan(session, qr(register(shop, "+79990003010"))));
        jdbc.update("""
                update loyalty.purchase_authorization
                set created_at = now() - interval '6 minutes',
                    expires_at = now() - interval '1 minute'
                where id = ?
                """, next);
        assertThat(confirm(session, next, "10.00", "expired")).contains("PURCHASE_EXPIRED");
        assertThat(authorizationStatus(next)).isEqualTo("EXPIRED");
        assertThat(operations(shop)).isZero();
    }

    @Test
    void revokedSessionDoesNotAccrue() throws Exception {
        Shop shop = shop("Отзыв");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = login(shop);
        workspace(session);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003011"))));
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andExpect(status().isOk()).andReturn();
        jdbc.update("update identity.staff_session set revoked_at = clock_timestamp() where staff_user_id = ?", shop.staffId);
        String revoked = mvc.perform(post("/staff/purchases")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .header("Idempotency-Key", "revoked")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(authorization, "10.00")))
                .andReturn().getResponse().getContentAsString();
        assertThat(revoked).contains("UNAUTHENTICATED");
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        assertThat(operations(shop)).isZero();
    }

    @Test
    void concurrentConfirmsOfOneAuthorizationAccrueOnce() throws Exception {
        Shop shop = shop("Гонка");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = login(shop);
        workspace(session);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003012"))));
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> left = pool.submit(() -> postConfirm(barrier, session, scanner, authorization, "10.00", "race"));
            Future<Integer> right = pool.submit(() -> postConfirm(barrier, session, scanner, authorization, "10.00", "race"));
            assertThat(java.util.List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS)))
                    .containsOnly(200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(balance(shop, membershipOf(authorization), "POINTS")).isEqualTo(1);
    }

    @Test
    void concurrentDailyQuotaCannotBeExceeded() throws Exception {
        Shop shop = shop("Квота");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 20_000, 100_000, 10_000, "0 seconds");
        Joined joined = register(shop, "+79990003013");
        Cookie leftSession = login(shop);
        workspace(leftSession);
        UUID leftAuth = authorization(scan(leftSession, qr(joined)));
        Shop colleague = colleague(shop);
        Cookie rightSession = login(colleague);
        workspace(rightSession);
        UUID rightAuth = authorization(scan(rightSession, qr(joined)));
        MvcResult leftPage = mvc.perform(get("/staff/qr").cookie(leftSession)).andReturn();
        MvcResult rightPage = mvc.perform(get("/staff/qr").cookie(rightSession)).andReturn();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> left = pool.submit(() -> postConfirm(barrier, leftSession, leftPage, leftAuth, "100.00", "quota-a"));
            Future<Integer> right = pool.submit(() -> postConfirm(barrier, rightSession, rightPage, rightAuth, "100.00", "quota-b"));
            assertThat(java.util.List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select coalesce(sum(gross_kopeks), 0) from loyalty.purchase_authorization
                where organization_id = ? and status = 'COMPLETED'
                """, Long.class, shop.organizationId)).isEqualTo(10_000);
    }

    @Test
    void coreCommitCountsAgainstStaffDailyLimitWhenFinalizationFails() throws Exception {
        Shop shop = shop("День сотрудника");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 500_000, "0 seconds");
        Cookie first = ready(shop);
        UUID authorization = authorization(scan(first, qr(register(shop, "+79990003101"))));
        partial(first, authorization, "150.00", "staff-daily-a");
        Cookie second = ready(shop);
        UUID followUp = authorization(scan(second, qr(register(shop, "+79990003102"))));
        assertThat(confirm(second, followUp, "150.00", "staff-daily-b")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(operationGross(shop)).isEqualTo(15_000);
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
    }

    @Test
    void coreCommitCountsAgainstMembershipDailyLimitWhenFinalizationFails() throws Exception {
        Shop shop = shop("День участия");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 20_000, "0 seconds");
        Joined member = register(shop, "+79990003103");
        Cookie first = ready(shop);
        UUID authorization = authorization(scan(first, qr(member)));
        partial(first, authorization, "150.00", "member-daily-a");
        Cookie colleague = ready(colleague(shop));
        UUID followUp = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, followUp, "150.00", "member-daily-b")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(operationGross(shop)).isEqualTo(15_000);
        assertThat(authorizationStatus(followUp)).isEqualTo("ACTIVE");
    }

    @Test
    void coreCommitCountsAgainstFrequencyLimitsWhenFinalizationFails() throws Exception {
        Shop shop = shop("Интервал");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "1 hour");
        Joined member = register(shop, "+79990003104");
        Cookie first = ready(shop);
        UUID authorization = authorization(scan(first, qr(member)));
        partial(first, authorization, "10.00", "frequency-a");
        Cookie colleague = ready(colleague(shop));
        UUID sameMember = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, sameMember, "10.00", "frequency-member")).contains("LIMIT_EXCEEDED");
        Cookie second = ready(shop);
        UUID otherMember = authorization(scan(second, qr(register(shop, "+79990003105"))));
        assertThat(confirm(second, otherMember, "10.00", "frequency-staff")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
    }

    @Test
    void cancelAfterCoreCommitKeepsThePurchaseInQuotas() throws Exception {
        Shop shop = shop("Отмена после проведения");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 20_000, "0 seconds");
        Joined member = register(shop, "+79990003106");
        Cookie first = ready(shop);
        UUID authorization = authorization(scan(first, qr(member)));
        UUID operation = partial(first, authorization, "150.00", "cancel-after-commit");
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(first)).andReturn();
        String cancelled = mvc.perform(post("/staff/purchases/cancel")
                        .cookie(first, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authorizationId\":\"" + authorization + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(cancelled).contains(operation.toString()).contains("\"replayed\":true");
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        Cookie sameStaff = ready(shop);
        UUID otherMember = authorization(scan(sameStaff, qr(register(shop, "+79990003107"))));
        assertThat(confirm(sameStaff, otherMember, "150.00", "cancel-staff-follow")).contains("LIMIT_EXCEEDED");
        Cookie colleague = ready(colleague(shop));
        UUID sameMembership = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, sameMembership, "150.00", "cancel-member-follow")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(operationGross(shop)).isEqualTo(15_000);
    }

    @Test
    void expiryAfterCoreCommitKeepsThePurchaseRecoverable() throws Exception {
        Shop shop = shop("Срок после проведения");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 20_000, "0 seconds");
        Joined member = register(shop, "+79990003108");
        Cookie first = ready(shop);
        UUID authorization = authorization(scan(first, qr(member)));
        UUID operation = partial(first, authorization, "150.00", "expiry-after-commit");
        jdbc.update("""
                update loyalty.purchase_authorization
                set created_at = now() - interval '6 minutes',
                    expires_at = now() - interval '1 minute'
                where id = ?
                """, authorization);
        String recovered = confirm(first, authorization, "150.00", "expiry-after-commit");
        assertThat(recovered).contains(operation.toString()).contains("\"replayed\":true").doesNotContain("PURCHASE_EXPIRED");
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        Cookie colleague = ready(colleague(shop));
        UUID followUp = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, followUp, "150.00", "expiry-follow")).contains("LIMIT_EXCEEDED");
        assertThat(operationGross(shop)).isEqualTo(15_000);
    }

    @Test
    void retryAfterCoreCommitRestoresTheOriginalOperation() throws Exception {
        Shop shop = shop("Повтор");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003109"))));
        UUID operation = partial(session, authorization, "150.00", "retry-same");
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> left = pool.submit(() -> postConfirm(barrier, session, scanner, authorization, "150.00", "retry-same"));
            Future<Integer> right = pool.submit(() -> postConfirm(barrier, session, scanner, authorization, "150.00", "retry-same"));
            assertThat(java.util.List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS)))
                    .containsOnly(200);
        } finally {
            pool.shutdownNow();
        }
        String replay = confirm(session, authorization, "150.00", "retry-same");
        assertThat(replay).contains(operation.toString()).contains("\"replayed\":true");
        assertThat(confirm(session, authorization, "151.00", "retry-same")).contains("IDEMPOTENCY_CONFLICT");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(operationGross(shop)).isEqualTo(15_000);
        assertThat(jdbc.queryForObject(
                "select id from loyalty.operation where organization_id = ?",
                UUID.class, shop.organizationId)).isEqualTo(operation);
    }

    @Test
    void recoveryAfterFinalizationCrashRestoresTheCommittedPurchase() throws Exception {
        Shop shop = shop("Восстановление");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 20_000, "0 seconds");
        Joined member = register(shop, "+79990003110");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(member)));
        UUID operation = partial(session, authorization, "150.00", "restart-recovery");
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        assertThat(purchases.reconcileOutstanding()).isPositive();
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(purchases.reconcileOutstanding()).isZero();
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        String current = mvc.perform(get("/staff/purchases/current")
                        .cookie(session, csrfCookie(scanner)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(current).contains("\"status\":\"COMPLETED\"").contains(operation.toString()).contains("\"pointsEarned\":8");
        jdbc.update("update identity.staff_session set revoked_at = clock_timestamp() where staff_user_id = ?", shop.staffId);
        Cookie colleague = ready(colleague(shop));
        UUID followUp = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, followUp, "150.00", "after-revoked-session")).contains("LIMIT_EXCEEDED");
        assertThat(operationGross(shop)).isEqualTo(15_000);
    }

    @Test
    void concurrentPurchasesCannotBypassAPartiallyFinalizedCommit() throws Exception {
        Shop daily = shop("Параллельная квота");
        program(daily, "POINTS", WebCardSeed.POINTS_RULES);
        policy(daily, 100_000, 500_000, 20_000, "0 seconds");
        Joined member = register(daily, "+79990003111");
        Cookie origin = ready(daily);
        partial(origin, authorization(scan(origin, qr(member))), "150.00", "concurrent-origin");
        Cookie left = ready(colleague(daily));
        Cookie right = ready(colleague(daily));
        UUID leftAuth = authorization(scan(left, qr(member)));
        UUID rightAuth = authorization(scan(right, qr(member)));
        MvcResult leftPage = mvc.perform(get("/staff/qr").cookie(left)).andReturn();
        MvcResult rightPage = mvc.perform(get("/staff/qr").cookie(right)).andReturn();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> leftResult = pool.submit(() -> postConfirm(barrier, left, leftPage, leftAuth, "100.00", "concurrent-left"));
            Future<Integer> rightResult = pool.submit(() -> postConfirm(barrier, right, rightPage, rightAuth, "100.00", "concurrent-right"));
            assertThat(java.util.List.of(leftResult.get(20, TimeUnit.SECONDS), rightResult.get(20, TimeUnit.SECONDS)))
                    .containsOnly(409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(operations(daily)).isEqualTo(1);
        assertThat(operationGross(daily)).isEqualTo(15_000);

        Shop frequency = shop("Параллельный интервал");
        program(frequency, "POINTS", WebCardSeed.POINTS_RULES);
        policy(frequency, 100_000, 500_000, 500_000, "1 hour");
        Joined frequent = register(frequency, "+79990003112");
        Cookie originFrequency = ready(frequency);
        partial(originFrequency, authorization(scan(originFrequency, qr(frequent))), "10.00", "concurrent-frequency");
        Cookie leftFrequency = ready(colleague(frequency));
        Cookie rightFrequency = ready(colleague(frequency));
        UUID leftFrequencyAuth = authorization(scan(leftFrequency, qr(frequent)));
        UUID rightFrequencyAuth = authorization(scan(rightFrequency, qr(frequent)));
        MvcResult leftFrequencyPage = mvc.perform(get("/staff/qr").cookie(leftFrequency)).andReturn();
        MvcResult rightFrequencyPage = mvc.perform(get("/staff/qr").cookie(rightFrequency)).andReturn();
        CyclicBarrier frequencyBarrier = new CyclicBarrier(2);
        ExecutorService frequencyPool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> leftResult = frequencyPool.submit(() -> postConfirm(
                    frequencyBarrier, leftFrequency, leftFrequencyPage, leftFrequencyAuth, "10.00", "frequency-left"));
            Future<Integer> rightResult = frequencyPool.submit(() -> postConfirm(
                    frequencyBarrier, rightFrequency, rightFrequencyPage, rightFrequencyAuth, "10.00", "frequency-right"));
            assertThat(java.util.List.of(leftResult.get(20, TimeUnit.SECONDS), rightResult.get(20, TimeUnit.SECONDS)))
                    .containsOnly(409);
        } finally {
            frequencyPool.shutdownNow();
        }
        assertThat(operations(frequency)).isEqualTo(1);
    }

    @Test
    void cancelAfterBindingPreventsTheCoreCommit() throws Exception {
        Shop shop = shop("Отмена раньше Core");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003301"))));
        int ledgerBefore = ledger(shop);
        int outboxBefore = outbox();
        try {
            ManualPurchaseService.runAfterNextBinding(() -> cancelNow(session, authorization));
            MvcResult continued = postPurchase(session, authorization, "150.00", "cancel-wins");
            assertThat(continued.getResponse().getStatus()).isEqualTo(409);
            assertThat(continued.getResponse().getContentAsString()).contains("PURCHASE_CLOSED");
        } finally {
            ManualPurchaseService.clearRaceHooks();
        }
        assertThat(authorizationStatus(authorization)).isEqualTo("CANCELLED");
        assertThat(operations(shop)).isZero();
        assertThat(ledger(shop)).isEqualTo(ledgerBefore);
        assertThat(outbox()).isEqualTo(outboxBefore);
    }

    @Test
    void confirmLockKeepsCancelFromHidingTheAccrual() throws Exception {
        Shop shop = shop("Подтверждение раньше отмены");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003302"))));
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ManualPurchaseService.runBeforeNextCore(() -> {
                holding.countDown();
                await(release);
            });
            Future<MvcResult> confirm = pool.submit(() -> postPurchase(session, authorization, "150.00", "confirm-wins"));
            assertThat(holding.await(15, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> cancel = pool.submit(() -> postCancel(session, authorization));
            Thread.sleep(300);
            assertThat(cancel.isDone()).isFalse();
            release.countDown();
            MvcResult confirmed = confirm.get(20, TimeUnit.SECONDS);
            MvcResult cancelled = cancel.get(20, TimeUnit.SECONDS);
            assertThat(confirmed.getResponse().getStatus()).isEqualTo(200);
            assertThat(confirmed.getResponse().getContentAsString()).contains("\"replayed\":false");
            assertThat(cancelled.getResponse().getStatus()).isEqualTo(200);
            assertThat(cancelled.getResponse().getContentAsString()).contains(operationId(authorization).toString());
            assertThat(operations(shop)).isEqualTo(1);
            assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        } finally {
            release.countDown();
            ManualPurchaseService.clearRaceHooks();
            pool.shutdownNow();
        }
    }

    @Test
    void cancelAfterFailedFinalizationKeepsTheCommittedOperation() throws Exception {
        Shop shop = shop("Отмена после сбоя");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 20_000, "0 seconds");
        Joined member = register(shop, "+79990003303");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(member)));
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ManualPurchaseService.failNextFinalization();
            ManualPurchaseService.runBeforeNextCore(() -> {
                holding.countDown();
                await(release);
            });
            Future<MvcResult> confirm = pool.submit(() -> postPurchase(session, authorization, "150.00", "finalize-fails"));
            assertThat(holding.await(15, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> cancel = pool.submit(() -> postCancel(session, authorization));
            Thread.sleep(300);
            assertThat(cancel.isDone()).isFalse();
            release.countDown();
            assertThat(confirm.get(20, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(503);
            String cancelled = cancel.get(20, TimeUnit.SECONDS).getResponse().getContentAsString();
            UUID operation = operationId(authorization);
            assertThat(cancelled).contains(operation.toString());
        } finally {
            release.countDown();
            ManualPurchaseService.clearFinalizationFault();
            ManualPurchaseService.clearRaceHooks();
            pool.shutdownNow();
        }
        purchases.reconcileOutstanding();
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(operationGross(shop)).isEqualTo(15_000);
        Cookie colleague = ready(colleague(shop));
        UUID followUp = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, followUp, "150.00", "after-failed-finalization")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void clearedBindingDoesNotCallCore() throws Exception {
        Shop shop = shop("Пустая привязка");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003304"))));
        try {
            ManualPurchaseService.runAfterNextBinding(() -> jdbc.update("""
                    update loyalty.purchase_authorization
                    set idempotency_key = null, request_hash = null, gross_kopeks = null
                    where id = ?
                    """, authorization));
            MvcResult continued = postPurchase(session, authorization, "150.00", "binding-cleared");
            assertThat(continued.getResponse().getStatus()).isEqualTo(409);
            assertThat(continued.getResponse().getContentAsString()).contains("PURCHASE_CLOSED");
        } finally {
            ManualPurchaseService.clearRaceHooks();
        }
        assertThat(operations(shop)).isZero();
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
    }

    @Test
    void abandonedReservationIsReleasedAfterRestart() throws Exception {
        Shop shop = shop("Брошенный резерв");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003305"))));
        try {
            ManualPurchaseService.runAfterNextBinding(() -> {
                throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Dependency unavailable");
            });
            assertThat(postPurchase(session, authorization, "150.00", "abandoned").getResponse().getStatus()).isEqualTo(503);
        } finally {
            ManualPurchaseService.clearRaceHooks();
        }
        assertThat(operations(shop)).isZero();
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        jdbc.update("update identity.staff_session set revoked_at = clock_timestamp() where staff_user_id = ?", shop.staffId);
        backdate(authorization);
        purchases.reconcileOutstanding();
        assertThat(authorizationStatus(authorization)).isEqualTo("EXPIRED");
        assertThat(storedGross(authorization)).isNull();
        Cookie again = ready(shop);
        UUID followUp = authorization(scan(again, qr(register(shop, "+79990003306"))));
        assertThat(confirm(again, followUp, "150.00", "after-release")).contains("\"replayed\":false");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void cleanupKeepsACommittedOperationThatWasNotFinalized() throws Exception {
        Shop shop = shop("Резерв с операцией");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 20_000, "1 hour");
        Joined member = register(shop, "+79990003307");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(member)));
        partial(session, authorization, "150.00", "cleanup-keeps");
        backdate(authorization);
        purchases.reconcileOutstanding();
        purchases.settleReservation(authorization);
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(operationGross(shop)).isEqualTo(15_000);
        Cookie colleague = ready(colleague(shop));
        UUID followUp = authorization(scan(colleague, qr(member)));
        assertThat(confirm(colleague, followUp, "10.00", "cleanup-follow")).contains("LIMIT_EXCEEDED");
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void cleanupWaitsUntilTheInFlightCoreDecides() throws Exception {
        Shop shop = shop("Очистка ждёт Core");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003308"))));
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ManualPurchaseService.runBeforeNextCore(() -> {
                holding.countDown();
                await(release);
            });
            Future<MvcResult> confirm = pool.submit(() -> postPurchase(session, authorization, "40.00", "inflight"));
            assertThat(holding.await(15, TimeUnit.SECONDS)).isTrue();
            Future<Void> cleanup = pool.submit(() -> {
                purchases.settleReservation(authorization);
                return null;
            });
            Thread.sleep(300);
            assertThat(cleanup.isDone()).isFalse();
            assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
            release.countDown();
            assertThat(confirm.get(20, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            cleanup.get(20, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            ManualPurchaseService.clearRaceHooks();
            pool.shutdownNow();
        }
        assertThat(authorizationStatus(authorization)).isEqualTo("COMPLETED");
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(ledger(shop)).isEqualTo(1);
    }

    @Test
    void expiredReservationDoesNotBlockTheNextOrganizationDay() throws Exception {
        Shop shop = shop("Следующие сутки");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 20_000, 500_000, "0 seconds");
        assertThat(jdbc.queryForObject(
                "select timezone_id from organizations.organization where id = ?",
                String.class, shop.organizationId)).isEqualTo("Europe/Moscow");
        Cookie session = ready(shop);
        UUID authorization = authorization(scan(session, qr(register(shop, "+79990003309"))));
        try {
            ManualPurchaseService.runAfterNextBinding(() -> {
                throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Dependency unavailable");
            });
            assertThat(postPurchase(session, authorization, "150.00", "yesterday").getResponse().getStatus()).isEqualTo(503);
        } finally {
            ManualPurchaseService.clearRaceHooks();
        }
        backdate(authorization);
        purchases.reconcileOutstanding();
        assertThat(storedGross(authorization)).isNull();
        UUID followUp = authorization(scan(session, qr(register(shop, "+79990003310"))));
        assertThat(confirm(session, followUp, "100.00", "next-day")).contains("\"replayed\":false");
        assertThat(operationGross(shop)).isEqualTo(10_000);
    }

    @Test
    void repeatedRecoveryDoesNotDuplicateOrReviveAReservation() throws Exception {
        Shop shop = shop("Повторное восстановление");
        program(shop, "POINTS", WebCardSeed.POINTS_RULES);
        policy(shop, 100_000, 500_000, 500_000, "0 seconds");
        Cookie session = ready(shop);
        UUID committed = authorization(scan(session, qr(register(shop, "+79990003311"))));
        partial(session, committed, "10.00", "repeat-committed");
        assertThat(purchases.reconcileOutstanding()).isPositive();
        assertThat(purchases.reconcileOutstanding()).isZero();
        assertThat(purchases.reconcileOutstanding()).isZero();
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(authorizationStatus(committed)).isEqualTo("COMPLETED");

        UUID abandoned = authorization(scan(session, qr(register(shop, "+79990003312"))));
        try {
            ManualPurchaseService.runAfterNextBinding(() -> {
                throw DomainFailure.of(503, "SERVICE_UNAVAILABLE", "Dependency unavailable");
            });
            postPurchase(session, abandoned, "10.00", "repeat-abandoned");
        } finally {
            ManualPurchaseService.clearRaceHooks();
        }
        backdate(abandoned);
        purchases.reconcileOutstanding();
        purchases.reconcileOutstanding();
        assertThat(authorizationStatus(abandoned)).isEqualTo("EXPIRED");
        UUID next = authorization(scan(session, qr(register(shop, "+79990003313"))));
        assertThat(confirm(session, next, "10.00", "repeat-next")).contains("\"replayed\":false");
        assertThat(operations(shop)).isEqualTo(2);
        assertThat(authorizationStatus(abandoned)).isEqualTo("EXPIRED");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for the race latch");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private void cancelNow(Cookie session, UUID authorization) {
        try {
            MvcResult cancelled = postCancel(session, authorization);
            if (cancelled.getResponse().getStatus() != 200) {
                throw new IllegalStateException("cancel status " + cancelled.getResponse().getStatus());
            }
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private MvcResult postPurchase(Cookie session, UUID authorization, String amount, String key) throws Exception {
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        return mvc.perform(post("/staff/purchases")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(authorization, amount)))
                .andReturn();
    }

    private MvcResult postCancel(Cookie session, UUID authorization) throws Exception {
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        return mvc.perform(post("/staff/purchases/cancel")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authorizationId\":\"" + authorization + "\"}"))
                .andReturn();
    }

    private void backdate(UUID authorization) {
        jdbc.update("""
                update loyalty.purchase_authorization a
                set created_at = v.ts,
                    expires_at = v.ts + interval '5 minutes'
                from (select clock_timestamp() - interval '2 days' as ts) v
                where a.id = ?
                """, authorization);
    }

    private Long storedGross(UUID authorization) {
        return jdbc.queryForObject(
                "select gross_kopeks from loyalty.purchase_authorization where id = ?",
                Long.class, authorization);
    }

    private Cookie ready(Shop shop) throws Exception {
        Cookie session = login(shop);
        workspace(session);
        return session;
    }

    private UUID partial(Cookie session, UUID authorization, String amount, String key) throws Exception {
        int outboxBefore = outbox();
        int ledgerBefore = jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where organization_id = (select organization_id from loyalty.purchase_authorization where id = ?)",
                Integer.class, authorization);
        MvcResult failed = faultConfirm(session, authorization, amount, key);
        assertThat(failed.getResponse().getStatus()).isEqualTo(503);
        assertThat(failed.getResponse().getContentAsString()).contains("SERVICE_UNAVAILABLE");
        assertThat(authorizationStatus(authorization)).isEqualTo("ACTIVE");
        assertThat(outbox()).isEqualTo(outboxBefore + 1);
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where organization_id = (select organization_id from loyalty.purchase_authorization where id = ?)",
                Integer.class, authorization)).isGreaterThan(ledgerBefore);
        return operationId(authorization);
    }

    private MvcResult faultConfirm(Cookie session, UUID authorization, String amount, String key) throws Exception {
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        ManualPurchaseService.failNextFinalization();
        try {
            return mvc.perform(post("/staff/purchases")
                            .cookie(session, csrfCookie(scanner))
                            .header("X-CSRF-TOKEN", csrfValue(scanner))
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(authorization, amount)))
                    .andReturn();
        } finally {
            ManualPurchaseService.clearFinalizationFault();
        }
    }

    private UUID operationId(UUID authorization) {
        return jdbc.queryForObject(
                "select id from loyalty.operation where idempotency_key = ?",
                UUID.class, authorization.toString());
    }

    private long operationGross(Shop shop) {
        return jdbc.queryForObject("""
                select coalesce(sum(gross_kopeks), 0)
                from loyalty.operation
                where organization_id = ? and kind = 'PURCHASE' and status in ('COMPLETED', 'PENDING')
                """, Long.class, shop.organizationId);
    }

    private int postConfirm(
            CyclicBarrier barrier, Cookie session, MvcResult scanner, UUID authorization, String amount, String key)
            throws Exception {
        barrier.await(15, TimeUnit.SECONDS);
        return mvc.perform(post("/staff/purchases")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(authorization, amount)))
                .andReturn().getResponse().getStatus();
    }

    private String confirm(Cookie session, UUID authorization, String amount, String key) throws Exception {
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andReturn();
        return mvc.perform(post("/staff/purchases")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(authorization, amount)))
                .andReturn().getResponse().getContentAsString();
    }

    private static String body(UUID authorization, String amount) {
        return "{\"authorizationId\":\"" + authorization + "\",\"amount\":\"" + amount + "\",\"confirmed\":true}";
    }

    private String scan(Cookie session, String payload) throws Exception {
        MvcResult scanner = mvc.perform(get("/staff/qr").cookie(session)).andExpect(status().isOk()).andReturn();
        return mvc.perform(post("/staff/qr/scan")
                        .cookie(session, csrfCookie(scanner))
                        .header("X-CSRF-TOKEN", csrfValue(scanner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payload\":\"" + payload + "\"}"))
                .andReturn().getResponse().getContentAsString();
    }

    private Cookie login(Shop shop) throws Exception {
        MvcResult page = mvc.perform(get("/staff/login")).andExpect(status().isOk()).andReturn();
        MvcResult logged = mvc.perform(post("/staff/login")
                        .param("username", username(shop))
                        .param("password", PASSWORD)
                        .with(csrf(page, "staff-csrf")))
                .andReturn();
        assertThat(logged.getResponse().getStatus()).isEqualTo(302);
        return logged.getResponse().getCookie(cookies.sessionName());
    }

    private void workspace(Cookie session) throws Exception {
        mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk());
    }

    private void choose(Cookie session, UUID locationId) throws Exception {
        MvcResult workspace = mvc.perform(get("/staff/workspace").cookie(session)).andExpect(status().isOk()).andReturn();
        mvc.perform(post("/staff/workspace/location")
                        .cookie(session)
                        .param("locationId", locationId.toString())
                        .with(csrf(workspace, "staff-csrf")))
                .andExpect(status().isFound());
    }

    private Joined register(Shop shop, String phone) throws Exception {
        String code = ("cafe-purchase-" + shop.organizationId.toString().replace("-", "")).substring(0, 40);
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, shop.organizationId, code);
        MvcResult form = mvc.perform(get("/join/" + code)).andReturn();
        MvcResult joined = mvc.perform(post("/join/" + code)
                        .param("phone", phone)
                        .param("accepted", "true")
                        .with(csrf(form, "customer-csrf")))
                .andExpect(status().isOk())
                .andReturn();
        Matcher recovery = RECOVERY.matcher(joined.getResponse().getContentAsString());
        assertThat(recovery.find()).isTrue();
        return new Joined(
                joined.getResponse().getCookie(customerCookies.sessionName()),
                joined.getResponse().getCookie(customerCookies.deviceName()));
    }

    private String qr(Joined joined) throws Exception {
        MvcResult card = mvc.perform(get("/card").cookie(joined.session(), joined.device())).andReturn();
        com.google.zxing.NotFoundException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            MvcResult result = mvc.perform(post("/card/qr").cookie(joined.session()).with(csrf(card, "customer-csrf")))
                    .andExpect(status().isOk())
                    .andReturn();
            byte[] png = result.getResponse().getContentAsByteArray();
            java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
            if (image == null) {
                continue;
            }
            try {
                return new com.google.zxing.MultiFormatReader().decode(new com.google.zxing.BinaryBitmap(
                        new com.google.zxing.common.HybridBinarizer(
                                new com.google.zxing.client.j2se.BufferedImageLuminanceSource(image))), java.util.Map.of(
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

    private Shop shop(String name) {
        WebCardSeed.Shop seeded = new WebCardSeed(jdbc).shop(UUID.randomUUID(), UUID.randomUUID(), name);
        String username = "p" + seeded.staffId().toString().replace("-", "").substring(0, 12);
        jdbc.update("update identity.staff_user set username_normalized = ?, password_hash = ? where id = ?",
                username, encoder.encode(PASSWORD), seeded.staffId());
        assign(new Shop(seeded.organizationId(), seeded.staffId(), seeded.locationId(), username), seeded.locationId());
        return new Shop(seeded.organizationId(), seeded.staffId(), seeded.locationId(), username);
    }

    private Shop colleague(Shop shop) {
        String username = "c" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, username, encoder.encode(PASSWORD));
        Shop colleague = new Shop(shop.organizationId, staff, shop.locationId, username);
        assign(colleague, shop.locationId);
        return colleague;
    }

    private void assign(Shop shop, UUID locationId) {
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                on conflict do nothing
                """, shop.organizationId, shop.staffId);
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                on conflict do nothing
                """, shop.organizationId, shop.staffId, locationId);
    }

    private UUID location(Shop shop, String name) {
        return jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, ?, 'Street', 'ACTIVE')
                returning id
                """, UUID.class, shop.organizationId, name);
    }

    private void program(Shop shop, String type, String rules) {
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 1, ?, cast(? as jsonb))
                """, shop.organizationId, type, rules);
    }

    private void policy(Shop shop, long check, long staff, long member, String interval) {
        jdbc.update("""
                insert into loyalty.manual_purchase_policy
                    (organization_id, currency_code, max_check_kopeks, max_staff_daily_kopeks,
                     max_membership_daily_kopeks, min_interval, updated_by_user_id)
                values (?, 'RUB', ?, ?, ?, cast(? as interval), ?)
                """, shop.organizationId, check, staff, member, interval, shop.staffId);
    }

    private String bearer(Shop shop) throws Exception {
        return mvc.perform(post("/v1/staff/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + shop.username + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
    }

    private static UUID authorization(String json) {
        Matcher matcher = AUTH.matcher(json);
        assertThat(matcher.find()).isTrue();
        return UUID.fromString(matcher.group(1));
    }

    private int ttlMinutes(UUID authorization) {
        return jdbc.queryForObject("""
                select extract(epoch from (expires_at - created_at))::int / 60
                from loyalty.purchase_authorization where id = ?
                """, Integer.class, authorization);
    }

    private String authorizationStatus(UUID authorization) {
        return jdbc.queryForObject(
                "select status from loyalty.purchase_authorization where id = ?", String.class, authorization);
    }

    private int authorizations(Shop shop) {
        return jdbc.queryForObject(
                "select count(*) from loyalty.purchase_authorization where organization_id = ?",
                Integer.class, shop.organizationId);
    }

    private int operations(Shop shop) {
        return jdbc.queryForObject(
                "select count(*) from loyalty.operation where organization_id = ?",
                Integer.class, shop.organizationId);
    }

    private int ledger(Shop shop) {
        return jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where organization_id = ?",
                Integer.class, shop.organizationId);
    }

    private int outbox() {
        return jdbc.queryForObject("select count(*) from infrastructure.outbox_event", Integer.class);
    }

    private long balance(Shop shop, UUID membership, String asset) {
        return jdbc.queryForObject("""
                select balance from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = ?
                """, Long.class, shop.organizationId, membership, asset);
    }

    private UUID membershipOf(UUID authorization) {
        return jdbc.queryForObject(
                "select membership_id from loyalty.purchase_authorization where id = ?", UUID.class, authorization);
    }

    private UUID joinedMembership(Joined joined) {
        return jdbc.queryForObject("""
                select membership_id from customers.customer_session where verifier_hash = ?
                """, UUID.class, dev.loyalty.platform.customer.CustomerTokens.sha256(joined.session().getValue(), 32));
    }

    private static String username(Shop shop) {
        return shop.username;
    }

    private RequestPostProcessor csrf(MvcResult page, String cookieName) {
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

    private record Shop(UUID organizationId, UUID staffId, UUID locationId, String username) {
    }

    private record Joined(Cookie session, Cookie device) {
    }
}
