package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import dev.loyalty.platform.customer.CustomerRegistrationService;
import dev.loyalty.platform.customer.CustomerSessionService;
import dev.loyalty.platform.customer.CustomerTokens;
import dev.loyalty.platform.customer.IssuedAccess;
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

@SpringBootTest(properties = {
        "loyalty.channels.web.enabled=true",
        "loyalty.customer.registration.enabled=true",
        "loyalty.customer.registration.sms-otp.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CustomerCredentialLifecycleIT {

    private static final String CODE = "lifecycle-enrollment-code-01";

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
    CustomerRegistrationService registration;

    @Autowired
    CustomerSessionService sessions;

    @AfterEach
    void clear() {
        new WebCardSeed(jdbc).clear();
    }

    @Test
    void recoveryDuringGraceRejectsPredecessorAndKeepsTheNewCredential() {
        WebCardSeed seed = new WebCardSeed(jdbc);
        Rotation rotation = rotate(seed, "Грация", "+79991000001");
        int sessionsBefore = liveSessions(rotation.customer());
        CustomerSessionService.RecoveryResult restored = sessions.recover(rotation.recoveryCode(), "203.0.113.40");

        assertThat(restored.restored()).isTrue();
        assertThat(sessions.open(null, rotation.predecessor(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(sessions.open(null, rotation.predecessor(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveSessions(rotation.customer())).isEqualTo(1);
        assertThat(sessionsBefore).isEqualTo(2);
        assertThat(sessions.open(restored.access().sessionToken(), restored.access().deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.OPEN);
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.trusted_device_grant
                where customer_id = ? and grace_until is not null
                """, Integer.class, rotation.customer())).isZero();
        assertThat(seed.effects().operation()).isZero();
    }

    @Test
    void logoutDuringGraceRejectsPredecessorAndSuccessor() {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "Выход", "+79991000002");
        sessions.logout(rotation.sessionToken(), rotation.deviceToken());

        assertThat(sessions.open(null, rotation.predecessor(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(sessions.open(rotation.sessionToken(), rotation.deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveSessions(rotation.customer())).isZero();
        assertThat(liveDevices(rotation.customer())).isZero();
    }

    @Test
    void logoutOfPredecessorDuringGraceRevokesTheSuccessor() {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "Цепочка", "+79991000003");
        sessions.logout(null, rotation.predecessor());

        assertThat(sessions.open(rotation.sessionToken(), rotation.deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveSessions(rotation.customer())).isZero();
        assertThat(liveDevices(rotation.customer())).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from customers.trusted_device_grant
                where customer_id = ? and grace_until is not null
                """, Integer.class, rotation.customer())).isZero();
    }

    @Test
    void refreshWaitsForRevocationAndDoesNotIssueASession() throws Exception {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "Блокировка", "+79991000004");
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, rotation.customer());
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<CustomerSessionService.OpenResult> refresh = pool.submit(
                        () -> sessions.open(null, rotation.predecessor(), true));
                assertThat(awaitLockWait(refresh)).isTrue();
                revokeCustomerCredentials(hold, rotation.customer());
                hold.commit();
                CustomerSessionService.OpenResult result = refresh.get(10, TimeUnit.SECONDS);
                assertThat(result.kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
                assertThat(result.sessionToken()).isNull();
                assertThat(result.deviceToken()).isNull();
            } finally {
                pool.shutdownNow();
                hold.rollback();
            }
        }
        assertThat(liveSessions(rotation.customer())).isZero();
        assertThat(liveDevices(rotation.customer())).isZero();
    }

    @Test
    void refreshAndRecoverySerializeOnTheCustomer() throws Exception {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "Гонка", "+79991000005");
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CustomerSessionService.OpenResult> refresh = pool.submit(() -> {
                barrier.await();
                return sessions.open(null, rotation.predecessor(), true);
            });
            Future<CustomerSessionService.RecoveryResult> recovery = pool.submit(() -> {
                barrier.await();
                return sessions.recover(rotation.recoveryCode(), "203.0.113.41");
            });
            assertThat(recovery.get(15, TimeUnit.SECONDS).restored()).isTrue();
            refresh.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(liveSessions(rotation.customer())).isEqualTo(1);
        assertThat(liveDevices(rotation.customer())).isEqualTo(1);
        assertThat(sessions.open(null, rotation.predecessor(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveSessions(rotation.customer())).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(distinct membership_id) from customers.customer_session where customer_id = ?
                """, Integer.class, rotation.customer())).isEqualTo(1);
    }

    @Test
    void refreshAndLogoutSerializeOnTheCustomer() throws Exception {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "ВыходГонка", "+79991000006");
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CustomerSessionService.OpenResult> refresh = pool.submit(() -> {
                barrier.await();
                return sessions.open(null, rotation.predecessor(), true);
            });
            Future<?> logout = pool.submit(() -> {
                barrier.await();
                sessions.logout(rotation.sessionToken(), rotation.deviceToken());
                return null;
            });
            refresh.get(15, TimeUnit.SECONDS);
            logout.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(sessions.open(null, rotation.predecessor(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(sessions.open(rotation.sessionToken(), rotation.deviceToken(), true).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveDevices(rotation.customer())).isZero();
    }

    @Test
    void idleExpiryIsEvaluatedAfterTheCustomerLock() throws Exception {
        IssuedAccess created = register(new WebCardSeed(jdbc), "Срок", "+79991000007");
        UUID customer = customer(created.deviceToken());
        expireSession(customer);
        jdbc.update("""
                update customers.trusted_device_grant
                set idle_expires_at = clock_timestamp() + interval '2 seconds'
                where customer_id = ? and revoked_at is null
                """, customer);
        assertThat(refreshAcrossLock(customer, created.deviceToken()).kind())
                .isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(liveSessions(customer)).isEqualTo(1);
        assertThat(liveDevices(customer)).isZero();
    }

    @Test
    void graceWindowIsEvaluatedAfterTheCustomerLock() throws Exception {
        Rotation rotation = rotate(new WebCardSeed(jdbc), "Окно", "+79991000008");
        jdbc.update("""
                update customers.trusted_device_grant
                set grace_until = clock_timestamp() + interval '2 seconds'
                where customer_id = ? and revoked_at is not null
                """, rotation.customer());
        int before = liveSessions(rotation.customer());
        CustomerSessionService.OpenResult result = refreshAcrossLock(rotation.customer(), rotation.predecessor());
        assertThat(result.kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.CLOSED);
        assertThat(result.sessionToken()).isNull();
        assertThat(liveSessions(rotation.customer())).isEqualTo(before);
    }

    @Test
    void serviceWorkerHasItsOwnConnectPolicyAndPagesStayStrict() throws Exception {
        mvc.perform(get("/sw.js"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; script-src 'self'; connect-src 'self'"));
        mvc.perform(get("/card"))
                .andExpect(header().string("Content-Security-Policy", containsString("default-src 'none'")))
                .andExpect(header().string("Content-Security-Policy", containsString("connect-src 'self'")))
                .andExpect(header().string("Content-Security-Policy", not(containsString("connect-src *"))))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get("/favicon.ico"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'"));
    }

    private IssuedAccess register(WebCardSeed seed, String cafe, String phone) {
        WebCardSeed.Shop shop = seed.shop(UUID.randomUUID(), UUID.randomUUID(), cafe);
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, shop.organizationId(), CODE);
        CustomerRegistrationService.RegistrationResult created = registration.register(CODE, phone, true);
        assertThat(created.kind()).isEqualTo(CustomerRegistrationService.RegistrationResult.Kind.CREATED);
        return created.access();
    }

    private Rotation rotate(WebCardSeed seed, String cafe, String phone) {
        IssuedAccess created = register(seed, cafe, phone);
        UUID customer = customer(created.deviceToken());
        expireSession(customer);
        CustomerSessionService.OpenResult rotated = sessions.open(null, created.deviceToken(), true);
        assertThat(rotated.kind()).isEqualTo(CustomerSessionService.OpenResult.Kind.OPEN);
        assertThat(rotated.deviceToken()).isNotEqualTo(created.deviceToken());
        return new Rotation(
                customer,
                created.deviceToken(),
                created.recoveryCode(),
                rotated.sessionToken(),
                rotated.deviceToken());
    }

    private void expireSession(UUID customer) {
        jdbc.update("""
                update customers.customer_session
                set created_at = clock_timestamp() - interval '2 days',
                    expires_at = clock_timestamp() - interval '1 day'
                where customer_id = ?
                """, customer);
    }

    private UUID customer(String deviceToken) {
        return jdbc.queryForObject("""
                select customer_id from customers.trusted_device_grant
                where verifier_hash = ?
                """, UUID.class, CustomerTokens.sha256(deviceToken, 32));
    }

    private int liveSessions(UUID customer) {
        return jdbc.queryForObject("""
                select count(*) from customers.customer_session
                where customer_id = ? and revoked_at is null
                """, Integer.class, customer);
    }

    private int liveDevices(UUID customer) {
        return jdbc.queryForObject("""
                select count(*) from customers.trusted_device_grant
                where customer_id = ? and revoked_at is null
                """, Integer.class, customer);
    }

    private CustomerSessionService.OpenResult refreshAcrossLock(UUID customer, String deviceToken) throws Exception {
        try (Connection hold = dataSource.getConnection()) {
            hold.setAutoCommit(false);
            lockCustomer(hold, customer);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<CustomerSessionService.OpenResult> refresh = pool.submit(
                        () -> sessions.open(null, deviceToken, true));
                assertThat(awaitLockWait(refresh)).isTrue();
                Thread.sleep(2500);
                hold.commit();
                return refresh.get(10, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                hold.rollback();
            }
        }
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

    private static void lockCustomer(Connection connection, UUID customer) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "select id from customers.customer where id = ? for update")) {
            statement.setObject(1, customer);
            statement.execute();
        }
    }

    private static void revokeCustomerCredentials(Connection connection, UUID customer) throws Exception {
        try (PreparedStatement sessions = connection.prepareStatement("""
                update customers.customer_session
                set revoked_at = clock_timestamp()
                where customer_id = ? and revoked_at is null
                """)) {
            sessions.setObject(1, customer);
            sessions.executeUpdate();
        }
        try (PreparedStatement devices = connection.prepareStatement("""
                update customers.trusted_device_grant
                set revoked_at = coalesce(revoked_at, clock_timestamp()), grace_until = null
                where customer_id = ?
                """)) {
            devices.setObject(1, customer);
            devices.executeUpdate();
        }
    }

    private record Rotation(
            UUID customer, String predecessor, String recoveryCode, String sessionToken, String deviceToken) {
    }
}
