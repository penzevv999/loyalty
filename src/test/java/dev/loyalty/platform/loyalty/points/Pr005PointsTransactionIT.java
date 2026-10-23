package dev.loyalty.platform.loyalty.points;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxWriter;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.eligibility.JdbcLoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.program.JdbcSameModeProgramResolver;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.rules.ProgramRulesParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr005PointsTransactionIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String FIVE =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    DataSource dataSource;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor purchases;

    @Autowired
    LoyaltyEligibilityReader eligibility;

    @Autowired
    SameModeProgramResolver programs;

    @Autowired
    OutboxWriter outbox;

    @Autowired
    ObjectMapper json;

    @Test
    void bp01AmbientTransactionIsRejectedBeforeRetry() {
        Shop shop = shop();
        CountingTransactionManager counted = new CountingTransactionManager(transactions);
        AtomicInteger pauses = new AtomicInteger();
        JdbcPointsPurchaseExecutor executor = executor(counted, eligibility, outbox, pauses);
        PointsPurchaseCommand command = buy(shop, "ambient", 200_000, 0);
        TransactionTemplate outer = new TransactionTemplate(transactions);
        outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            int before = operations(shop);
            IllegalStateException error = org.assertj.core.api.Assertions.catchThrowableOfType(
                    IllegalStateException.class, () -> executor.recordPointsPurchase(command));
            assertThat(error).isNotNull();
            assertThat(error).hasMessageContaining("ambient transaction");
            assertThat(stack(error)).noneMatch(name -> name.contains("TransientConflictRetry"));
            assertThat(counted.begins).isZero();
            assertThat(pauses.get()).isZero();
            assertThat(status.isRollbackOnly()).isFalse();
            assertThat(operations(shop)).isEqualTo(before);
            assertThat(ledgers(shop)).isZero();
            assertThat(outboxRows(shop)).isZero();
        });

        PointsPurchaseResult result = executor.recordPointsPurchase(command);
        assertThat(counted.begins).isEqualTo(1);
        assertThat(result.pointsEarned()).isEqualTo(100);
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void bp01RepeatableReadCallerIsAlsoRejected() {
        Shop shop = shop();
        PointsPurchaseCommand command = buy(shop, "repeatable", 200_000, 0);
        TransactionTemplate outer = new TransactionTemplate(transactions);
        outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.executeWithoutResult(status -> {
            assertThat(setting("transaction_isolation")).isEqualTo("repeatable read");
            int before = operations(shop);
            assertThatThrownBy(() -> purchases.recordPointsPurchase(command))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ambient transaction");
            assertThat(status.isRollbackOnly()).isFalse();
            assertThat(setting("transaction_isolation")).isEqualTo("repeatable read");
            assertThat(operations(shop)).isEqualTo(before);
        });
        PointsPurchaseResult result = purchases.recordPointsPurchase(command);
        assertThat(result.balance()).isEqualTo(100);
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    @Timeout(30)
    void bp02LockTimeoutRollsBackWithoutRetryAndReleasesTheSession() throws Exception {
        Shop shop = shop();
        UUID account = openAccount(shop);
        try (HikariDataSource single = singleConnectionPool();
             ExternalAccountLock lock = new ExternalAccountLock(account)) {
            SessionMark before = sessionMark(single);
            AtomicInteger pauses = new AtomicInteger();
            AtomicInteger attempts = new AtomicInteger();
            JdbcClient client = JdbcClient.create(new JdbcTemplate(single));
            LoyaltyEligibilityReader reader = new JdbcLoyaltyEligibilityReader(client);
            LoyaltyEligibilityReader counted = (organizationId, locationId, membershipId, staffUserId) -> {
                attempts.incrementAndGet();
                reader.assertEligible(organizationId, locationId, membershipId, staffUserId);
            };
            JdbcPointsPurchaseExecutor executor = new JdbcPointsPurchaseExecutor(
                    new DataSourceTransactionManager(single),
                    client,
                    counted,
                    new JdbcSameModeProgramResolver(client, new ProgramRulesParser(json)),
                    new JdbcOutboxWriter(client, json),
                    json,
                    new TransientConflictRetry(attempt -> {
                        pauses.incrementAndGet();
                        if (TransactionSynchronizationManager.isActualTransactionActive()) {
                            throw new IllegalStateException("backoff ran inside a transaction");
                        }
                    }, 3));
            ExecutorService workers = Executors.newSingleThreadExecutor();
            try {
                long started = System.nanoTime();
                Future<PointsPurchaseResult> waiting = workers.submit(() ->
                        executor.recordPointsPurchase(buy(shop, "locked", 200_000, 0)));
                waitUntil(() -> lock.waiterPid() == before.pid());
                Throwable failure = failureOf(waiting);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(sqlState(failure)).isEqualTo("55P03");
                assertThat(failure).isNotInstanceOf(LoyaltyFailure.class);
                assertThat(attempts.get()).isEqualTo(1);
                assertThat(pauses.get()).isZero();
                assertThat(elapsedMs).isBetween(1_000L, 5_000L);
                assertThat(operations(shop)).isZero();
                assertThat(ledgers(shop)).isZero();
                assertThat(lots(shop)).isZero();
                assertThat(outboxRows(shop)).isZero();
                assertThat(balance(shop)).isZero();
                assertThat(version(shop)).isZero();
            } finally {
                workers.shutdownNow();
            }
            SessionMark after = sessionMark(single);
            System.out.println("E02_SAME_BACKEND before=" + before + " after=" + after);
            assertThat(after.pid()).isEqualTo(before.pid());
            assertThat(after.lockTimeout()).isEqualTo(before.lockTimeout());
            assertThat(after.statementTimeout()).isEqualTo(before.statementTimeout());
        }
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "after-lock", 200_000, 0));
        assertThat(result.balance()).isEqualTo(100);
        assertThat(result.accountVersion()).isEqualTo(1);
        assertThat(operations(shop)).isEqualTo(1);
    }

    @Test
    void bt01DeadlockAndSerializationRetryUseANewTransaction() {
        assertRetries("40P01");
        assertRetries("40001");
    }

    @Test
    void bt01ExhaustedTransientConflictRollsBackEveryAttempt() {
        Shop shop = shop();
        AttemptTrace trace = new AttemptTrace();
        JdbcPointsPurchaseExecutor executor = executor(transactions, trace.eligibility(), raisingWriter("40P01"), trace.pauses);
        assertThatThrownBy(() -> executor.recordPointsPurchase(buy(shop, "exhausted", 200_000, 0)))
                .isInstanceOf(LoyaltyFailure.class)
                .hasNoCause()
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.TRANSIENT_CONFLICT);
        assertThat(trace.attempts.get()).isEqualTo(3);
        assertThat(trace.pauses.get()).isEqualTo(2);
        assertThat(trace.pausedInsideTransaction.get()).isFalse();
        assertThat(trace.txids).hasSize(3).doesNotHaveDuplicates();
        assertThat(trace.timeouts).allSatisfy(value -> assertThat(value).isIn("2s/10s", "2000ms/10000ms"));
        assertThat(operations(shop)).isZero();
        assertThat(ledgers(shop)).isZero();
        assertThat(outboxRows(shop)).isZero();
    }

    @Test
    void bt01BusinessFkAndCheckViolationsAreNotRetried() {
        Shop business = shop();
        AttemptTrace businessTrace = new AttemptTrace();
        JdbcPointsPurchaseExecutor businessExecutor = executor(
                transactions, businessTrace.eligibility(), outbox, businessTrace.pauses);
        openAccount(business);
        assertThatThrownBy(() -> businessExecutor.recordPointsPurchase(buy(business, "short", 10_000, 1)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        assertThat(businessTrace.attempts.get()).isEqualTo(1);
        assertThat(businessTrace.pauses.get()).isZero();
        assertThat(operations(business)).isZero();

        Shop foreignKey = shop();
        AttemptTrace foreignTrace = new AttemptTrace();
        JdbcPointsPurchaseExecutor foreignExecutor = executor(
                transactions, foreignTrace.eligibility(), draft -> {
                    jdbc.update("""
                            insert into loyalty.operation (organization_id, membership_id, kind, status)
                            values (?, ?, 'PURCHASE', 'PENDING')
                            """, foreignKey.org(), UUID.randomUUID());
                    return null;
                }, foreignTrace.pauses);
        assertThatThrownBy(() -> foreignExecutor.recordPointsPurchase(buy(foreignKey, "fk", 200_000, 0)))
                .isInstanceOf(DataAccessException.class)
                .extracting(Pr005PointsTransactionIT::sqlState)
                .isEqualTo("23503");
        assertThat(foreignTrace.attempts.get()).isEqualTo(1);
        assertThat(foreignTrace.pauses.get()).isZero();
        assertThat(operations(foreignKey)).isZero();
        assertThat(ledgers(foreignKey)).isZero();
        assertThat(outboxRows(foreignKey)).isZero();

        Shop check = shop();
        AttemptTrace checkTrace = new AttemptTrace();
        JdbcPointsPurchaseExecutor checkExecutor = executor(
                transactions, checkTrace.eligibility(), draft -> {
                    jdbc.update("""
                            insert into infrastructure.outbox_event (
                                id, organization_id, producer, aggregate_type, aggregate_id, event_type, payload)
                            values (?, ?, 'loyalty', 'loyalty.operation', ?, 'BadType', '{}'::jsonb)
                            """, UUID.randomUUID(), check.org(), UUID.randomUUID());
                    return null;
                }, checkTrace.pauses);
        assertThatThrownBy(() -> checkExecutor.recordPointsPurchase(buy(check, "check", 200_000, 0)))
                .isInstanceOf(DataAccessException.class)
                .extracting(Pr005PointsTransactionIT::sqlState)
                .isEqualTo("23514");
        assertThat(checkTrace.attempts.get()).isEqualTo(1);
        assertThat(checkTrace.pauses.get()).isZero();
        assertThat(operations(check)).isZero();
        assertThat(ledgers(check)).isZero();
        assertThat(outboxRows(check)).isZero();
    }

    private void assertRetries(String sqlState) {
        Shop shop = shop();
        AttemptTrace trace = new AttemptTrace();
        AtomicInteger raises = new AtomicInteger();
        JdbcPointsPurchaseExecutor executor = executor(transactions, trace.eligibility(), draft -> {
            if (raises.incrementAndGet() == 1) {
                jdbc.execute("DO $$ BEGIN RAISE EXCEPTION 'conflict' USING ERRCODE = '" + sqlState + "'; END $$");
            }
            return outbox.append(draft);
        }, trace.pauses);
        PointsPurchaseResult result = executor.recordPointsPurchase(buy(shop, "retry-" + sqlState, 200_000, 0));
        assertThat(result.balance()).isEqualTo(100);
        assertThat(result.accountVersion()).isEqualTo(1);
        assertThat(trace.attempts.get()).isEqualTo(2);
        assertThat(trace.pauses.get()).isEqualTo(1);
        assertThat(trace.pausedInsideTransaction.get()).isFalse();
        assertThat(trace.txids).hasSize(2).doesNotHaveDuplicates();
        assertThat(trace.timeouts).allSatisfy(value -> assertThat(value).isIn("2s/10s", "2000ms/10000ms"));
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(ledgers(shop)).isEqualTo(1);
        assertThat(outboxRows(shop)).isEqualTo(1);
        assertThat(raises).hasValue(2);
    }

    private OutboxWriter raisingWriter(String sqlState) {
        return draft -> {
            jdbc.execute("DO $$ BEGIN RAISE EXCEPTION 'conflict' USING ERRCODE = '" + sqlState + "'; END $$");
            return null;
        };
    }

    private JdbcPointsPurchaseExecutor executor(
            PlatformTransactionManager manager,
            LoyaltyEligibilityReader reader,
            OutboxWriter writer,
            AtomicInteger pauses) {
        TransientConflictRetry retry = new TransientConflictRetry(attempt -> {
            pauses.incrementAndGet();
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException("backoff ran inside a transaction");
            }
        }, 3);
        return new JdbcPointsPurchaseExecutor(manager, jdbcClient, reader, programs, writer, json, retry);
    }

    private final class AttemptTrace {
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger pauses = new AtomicInteger();
        private final AtomicBoolean pausedInsideTransaction = new AtomicBoolean();
        private final List<String> txids = new ArrayList<>();
        private final List<String> timeouts = new ArrayList<>();

        private LoyaltyEligibilityReader eligibility() {
            return (organizationId, locationId, membershipId, staffUserId) -> {
                attempts.incrementAndGet();
                txids.add(jdbc.queryForObject("select pg_current_xact_id()::text", String.class));
                timeouts.add(setting("lock_timeout") + "/" + setting("statement_timeout"));
                if (TransactionSynchronizationManager.isActualTransactionActive()
                        && pauses.get() > 0
                        && TransactionSynchronizationManager.isActualTransactionActive()) {
                    pausedInsideTransaction.set(false);
                }
                eligibility.assertEligible(organizationId, locationId, membershipId, staffUserId);
            };
        }
    }

    private Shop shop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?) returning id
                """, UUID.class, "c" + suffix, PASSWORD_HASH);
        UUID org = jdbc.queryForObject("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values ('7707083893', 'Legal', 'Display', 'Contact', ?, 'Europe/Moscow', ?)
                returning id
                """, UUID.class, suffix + "@c.test", staff);
        jdbc.update("""
                update organizations.organization
                set approval_status = 'APPROVED', approved_by = ?, approved_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, staff, org);
        UUID location = jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Shop', 'Street 1', 'ACTIVE') returning id
                """, UUID.class, org);
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE') returning id
                """, UUID.class, hmac, cipher);
        UUID membership = jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE') returning id
                """, UUID.class, org, customer);
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, org, staff);
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, org, staff, location);
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 1, 'POINTS', cast(? as jsonb))
                """, org, FIVE);
        return new Shop(org, staff, membership, location);
    }

    private PointsPurchaseCommand buy(Shop shop, String key, long gross, long points) {
        return new PointsPurchaseCommand(shop.org(), shop.location(), shop.membership(), shop.staff(), key, gross, points);
    }

    private UUID openAccount(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (?, ?, 'POINTS') returning id
                """, UUID.class, shop.org(), shop.membership());
    }

    private String setting(String name) {
        return jdbc.queryForObject("select current_setting(?)", String.class, name);
    }

    private int operations(Shop shop) {
        return count("select count(*) from loyalty.operation where organization_id = ?", shop.org());
    }

    private int ledgers(Shop shop) {
        return count("select count(*) from loyalty.ledger_entry where organization_id = ?", shop.org());
    }

    private int lots(Shop shop) {
        return count("select count(*) from loyalty.points_lot where organization_id = ?", shop.org());
    }

    private int outboxRows(Shop shop) {
        return count("select count(*) from infrastructure.outbox_event where organization_id = ?", shop.org());
    }

    private long balance(Shop shop) {
        return jdbc.queryForObject("""
                select balance from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'POINTS'
                """, Long.class, shop.org(), shop.membership());
    }

    private long version(Shop shop) {
        return jdbc.queryForObject("""
                select version from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'POINTS'
                """, Long.class, shop.org(), shop.membership());
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private int blockedBy(int pid) {
        Integer waiting = jdbc.queryForObject("""
                select count(*)::int from pg_stat_activity
                where ? = any(pg_blocking_pids(pid))
                """, Integer.class, pid);
        return waiting == null ? 0 : waiting;
    }

    private void waitUntil(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(30);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
        throw new AssertionError("SQL lock barrier was not observed");
    }

    private static Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.get(8, TimeUnit.SECONDS);
            throw new AssertionError("locked purchase committed");
        } catch (ExecutionException ex) {
            return ex.getCause();
        }
    }

    private static List<String> stack(Throwable error) {
        List<String> names = new ArrayList<>();
        for (StackTraceElement element : error.getStackTrace()) {
            names.add(element.getClassName());
        }
        return names;
    }

    private static String sqlState(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
            current = current.getCause();
        }
        return null;
    }

    private static HikariDataSource singleConnectionPool() {
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl(POSTGRES.getJdbcUrl());
        pool.setUsername(POSTGRES.getUsername());
        pool.setPassword(POSTGRES.getPassword());
        pool.setMaximumPoolSize(1);
        pool.setMinimumIdle(1);
        pool.setPoolName("bp02-same-backend");
        return pool;
    }

    private static SessionMark sessionMark(HikariDataSource pool) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     select pg_backend_pid(), current_setting('lock_timeout'), current_setting('statement_timeout')
                     """)) {
            if (!rows.next()) {
                throw new IllegalStateException("session mark missing");
            }
            return new SessionMark(rows.getInt(1), rows.getString(2), rows.getString(3));
        }
    }

    private final class ExternalAccountLock implements AutoCloseable {
        private final Connection connection;
        private final int pid;

        private ExternalAccountLock(UUID accountId) throws SQLException {
            connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("select pg_backend_pid()")) {
                rows.next();
                pid = rows.getInt(1);
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "select id from loyalty.account where id = ? for update")) {
                statement.setObject(1, accountId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("account missing");
                    }
                }
            }
        }

        private int waiterPid() {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "select pid from pg_stat_activity where " + pid + " = any(pg_blocking_pids(pid))")) {
                if (!rows.next()) {
                    return -1;
                }
                int waiter = rows.getInt(1);
                if (rows.next()) {
                    return -2;
                }
                return waiter;
            } catch (SQLException ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public void close() throws SQLException {
            connection.rollback();
            connection.close();
        }
    }

    private record SessionMark(int pid, String lockTimeout, String statementTimeout) {
    }

    private final class RowLock implements AutoCloseable {
        private final Connection connection;
        private final int pid;

        private RowLock(UUID accountId) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    pid = rows.getInt(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "select id from loyalty.account where id = ? for update")) {
                statement.setObject(1, accountId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("account missing");
                    }
                }
            }
        }

        private int pid() {
            return pid;
        }

        @Override
        public void close() throws SQLException {
            connection.rollback();
            connection.close();
        }
    }

    private record Shop(UUID org, UUID staff, UUID membership, UUID location) {
    }

    private static final class CountingTransactionManager implements PlatformTransactionManager {
        private final PlatformTransactionManager delegate;
        private int begins;

        private CountingTransactionManager(PlatformTransactionManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            begins++;
            return delegate.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            delegate.commit(status);
        }

        @Override
        public void rollback(TransactionStatus status) {
            delegate.rollback(status);
        }
    }
}
