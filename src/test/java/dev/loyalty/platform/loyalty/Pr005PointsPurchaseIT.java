package dev.loyalty.platform.loyalty;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import javax.sql.DataSource;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxDraftRejectedException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.points.JdbcPointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr005PointsPurchaseIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String FIVE =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}";
    private static final String FULL =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":100,\"pointsLifetimeDays\":30}";
    private static final String ONE =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":1,\"maxRedemptionPercent\":100,\"pointsLifetimeDays\":30}";
    private static final String TIGHT =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":1,\"pointsLifetimeDays\":30}";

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
    PointsPurchaseExecutor purchases;

    @Autowired
    LoyaltyEligibilityReader eligibility;

    @Autowired
    SameModeProgramResolver programs;

    @Autowired
    OutboxWriter outbox;

    @Autowired
    ObjectMapper json;

    @Test
    void postgres17AndFlywayVersionsOneThroughFour() {
        String version = jdbc.queryForObject("select version()", String.class);
        System.out.println("PR005_PG_VERSION " + version);
        assertThat(version).contains("PostgreSQL 17");
        assertThat(jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
    }

    @Test
    @Timeout(90)
    void lcr13ConcurrentFirstPurchasesCreateOneAccount() throws Exception {
        Shop shop = shopWith(FIVE);
        try (RowLock org = new RowLock(
                "select id from organizations.organization where id = ? for update", shop.org())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<PointsPurchaseResult> left = pool.submit(() ->
                        purchases.recordPointsPurchase(buy(shop, "first-a", 200_000, 0)));
                Future<PointsPurchaseResult> right = pool.submit(() ->
                        purchases.recordPointsPurchase(buy(shop, "first-b", 200_000, 0)));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(org.pid()).isEmpty(), this::barrierEvidence);
                assertThat(accounts(shop)).isZero();
                org.release();
                PointsPurchaseResult first = left.get(30, TimeUnit.SECONDS);
                PointsPurchaseResult second = right.get(30, TimeUnit.SECONDS);
                assertThat(accounts(shop)).isEqualTo(1);
                assertThat(first.accountId()).isEqualTo(second.accountId());
                assertThat(List.of(first.operationId(), second.operationId())).doesNotHaveDuplicates();
                assertThat(balance(shop)).isEqualTo(200);
                assertThat(version(shop)).isEqualTo(2);
                assertThat(operations(shop)).isEqualTo(2);
                assertThat(ledger(shop)).hasSize(2);
                assertThat(sum(ledger(shop), "account_delta")).isEqualTo(200);
                assertThat(numbers(ledger(shop), "account_sequence")).containsExactly(1L, 2L);
                assertThat(lots(shop)).isEqualTo(2);
                assertThat(jdbc.queryForList(
                        "select remaining_quantity from loyalty.points_lot where organization_id = ?",
                        Long.class, shop.org())).containsExactlyInAnyOrder(100L, 100L);
                assertThat(outboxCount(shop)).isEqualTo(2);
            } finally {
                org.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void lcr14AndLcr21PurchaseCommitsOperationLedgerOutboxAndExampleAmounts() {
        Shop shop = shopWith(FIVE);
        UUID prior = openAccount(shop);
        UUID priorLot = addLot(shop, prior, 100, later("30 days"));
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "example", 50_000, 100));

        assertThat(result.grossKopeks()).isEqualTo(50_000);
        assertThat(result.cashKopeks()).isEqualTo(40_000);
        assertThat(result.pointsRedeemed()).isEqualTo(100);
        assertThat(result.pointsEarned()).isEqualTo(20);
        assertThat(result.balance()).isEqualTo(20);
        assertThat(result.accountVersion()).isEqualTo(3);
        assertFinancial(shop, result, "PURCHASE", 20, 3, 40_000, 20);
        assertThat(lotRemaining(priorLot)).isZero();
        UUID earnedLot = jdbc.queryForObject("""
                select id from loyalty.points_lot
                where origin_operation_id = ? and id <> ?
                """, UUID.class, result.operationId(), priorLot);
        assertThat(lotRemaining(earnedLot)).isEqualTo(20);
        assertThat(lotState(earnedLot)).isEqualTo("ACTIVE");
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(ledger).hasSize(3);
        assertThat(numbers(ledger, "account_sequence")).containsExactly(1L, 2L, 3L);
        assertThat(sum(ledger, "account_delta")).isEqualTo(20);
        assertThat(text(ledger.get(1), "entry_type")).isEqualTo("POINTS_SPEND");
        assertThat(number(ledger.get(1), "account_delta")).isEqualTo(-100);
        assertThat(number(ledger.get(1), "lot_delta")).isEqualTo(-100);
        assertThat(uuid(ledger.get(1), "points_lot_id")).isEqualTo(priorLot);
        assertThat(text(ledger.get(2), "entry_type")).isEqualTo("POINTS_EARN");
        assertThat(number(ledger.get(2), "lot_delta")).isEqualTo(20);
        assertThat(uuid(ledger.get(2), "points_lot_id")).isEqualTo(earnedLot);
        assertOutbox(result.operationId(), "PURCHASE", 3, 20, 100, 20, 0);
    }

    @Test
    void lcr14ForcedOutboxFailureRollsBackLedgerAndAccount() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseExecutor failing = new JdbcPointsPurchaseExecutor(
                transactions, jdbcClient, eligibility, programs,
                draft -> {
                    throw new OutboxDraftRejectedException("FORCED");
                },
                json);
        assertThatThrownBy(() -> failing.recordPointsPurchase(buy(shop, "rollback", 50_000, 0)))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThat(accounts(shop)).isZero();
        assertThat(operations(shop)).isZero();
        assertThat(ledger(shop)).isEmpty();
        assertThat(lots(shop)).isZero();
        assertThat(outboxCount(shop)).isZero();
    }

    @Test
    void lcr15ReplayReturnsStoredSnapshotAfterLaterPurchaseAndRulesChange() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseCommand first = buy(shop, "replay", 200_000, 0);
        PointsPurchaseResult original = purchases.recordPointsPurchase(first);
        PointsPurchaseResult later = purchases.recordPointsPurchase(buy(shop, "later", 200_000, 0));
        program(shop.org(), 2, "POINTS", "{\"earn\":1}");
        int operationsBefore = operations(shop);
        int ledgerBefore = ledger(shop).size();
        int outboxBefore = outboxCount(shop);

        PointsPurchaseResult replay = purchases.recordPointsPurchase(first);
        JsonNode stored = json.readTree(text(operation(original.operationId()), "snapshot"));

        assertThat(original.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.operationId()).isEqualTo(original.operationId());
        assertThat(replay.accountId()).isEqualTo(original.accountId());
        assertThat(replay.balance()).isEqualTo(original.balance()).isEqualTo(100);
        assertThat(replay.accountVersion()).isEqualTo(original.accountVersion()).isEqualTo(1);
        assertThat(replay.pointsEarned()).isEqualTo(100);
        assertThat(replay.committedAt()).isEqualTo(original.committedAt());
        assertThat(later.balance()).isEqualTo(200);
        assertThat(later.accountVersion()).isEqualTo(2);
        assertThat(balance(shop)).isEqualTo(200);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
        assertThat(ledger(shop)).hasSize(ledgerBefore);
        assertThat(outboxCount(shop)).isEqualTo(outboxBefore);
        assertThatThrownBy(() -> purchases.recordPointsPurchase(buy(shop, "after-bad-rules", 200_000, 0)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_RULES);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
    }

    @Test
    void lcr16SameKeyWithDifferentRequestDoesNotLeakSnapshot() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseResult original = purchases.recordPointsPurchase(buy(shop, "once", 50_000, 0));
        UUID otherMember = anotherMembership(shop);
        UUID otherStaff = anotherBarista(shop);
        UUID otherLocation = anotherLocation(shop);
        int operationsBefore = operations(shop);
        int ledgerBefore = ledger(shop).size();
        int outboxBefore = outboxCount(shop);
        assertReused(shop, new PointsPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), "once", 40_000, 0), original);
        assertReused(shop, new PointsPurchaseCommand(
                shop.org(), shop.location(), otherMember, shop.staff(), "once", 50_000, 0), original);
        assertReused(shop, new PointsPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), otherStaff, "once", 50_000, 0), original);
        assertReused(shop, new PointsPurchaseCommand(
                shop.org(), otherLocation, shop.membership(), shop.staff(), "once", 50_000, 0), original);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
        assertThat(ledger(shop)).hasSize(ledgerBefore);
        assertThat(outboxCount(shop)).isEqualTo(outboxBefore);
        assertThat(balance(shop)).isEqualTo(original.balance());
        assertThat(version(shop)).isEqualTo(original.accountVersion());
    }

    @Test
    @Timeout(60)
    void archivedLocationSerializesAheadOfPurchaseAndDeniesWithoutFinancialEffect() throws Exception {
        Shop shop = shopWith(FIVE);
        PointsPurchaseResult original = purchases.recordPointsPurchase(buy(shop, "seed", 50_000, 0));
        PointsFinancialState before = pointsFinancialState(shop);
        System.out.println("WP3_BEFORE accounts=" + before.accounts()
                + " lots=" + before.lots()
                + " ledger=" + before.ledger().size()
                + " operations=" + before.operations().size()
                + " outbox=" + before.outbox().size());
        String timeoutsBefore = sessionTimeouts();
        PointsPurchaseExecutor extended = purchaseWithExtendedLockWait();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (LocationArchive archive = new LocationArchive(shop.org(), shop.location())) {
            Future<PointsPurchaseResult> raced = pool.submit(() -> extended.recordPointsPurchase(
                    buy(shop, "after-archive", 50_000, 0)));
            waitUntil(() -> !blockedBy(archive.pid()).isEmpty(),
                    () -> "purchase did not wait on the owner organization lock\n" + barrierEvidence());
            List<String> blocked = blockedBy(archive.pid());
            String evidence = barrierEvidence();
            System.out.println("WP3_RACE holderPid=" + archive.pid()
                    + " blocked=" + blocked
                    + " evidence=" + evidence);
            assertThat(blocked).isNotEmpty();
            assertThat(String.join("\n", blocked)).contains("organizations.organization");
            archive.commit();
            Object result = outcome(raced);
            assertThat(result).isInstanceOf(LoyaltyFailure.class);
            LoyaltyFailure failure = (LoyaltyFailure) result;
            assertThat(failure.code()).isEqualTo(LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
            assertThat(failure).hasMessage(LoyaltyErrorCode.LOCATION_NOT_ACTIVE.name());
        } finally {
            pool.shutdownNow();
        }
        PointsFinancialState after = pointsFinancialState(shop);
        assertThat(after).isEqualTo(before);
        System.out.println("WP3_AFTER equal accounts=" + after.accounts().size()
                + " lots=" + after.lots().size()
                + " ledger=" + after.ledger().size()
                + " operations=" + after.operations().size()
                + " outbox=" + after.outbox().size()
                + " balance=" + original.balance()
                + " version=" + original.accountVersion());
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.operation where organization_id = ? and status = 'PENDING'",
                Integer.class, shop.org())).isZero();
        assertThat(jdbc.queryForObject(
                "select lifecycle_status from organizations.location where id = ?",
                String.class, shop.location())).isEqualTo("ARCHIVED");
        assertThat(jdbc.queryForObject(
                "select status from organizations.location_assignment where organization_id = ? and location_id = ?",
                String.class, shop.org(), shop.location())).isEqualTo("INACTIVE");
        assertThat(balance(shop)).isEqualTo(original.balance());
        assertThat(version(shop)).isEqualTo(original.accountVersion());
        assertThat(sessionTimeouts()).isEqualTo(timeoutsBefore);
    }

    @Test
    void locationArchiveReleasesTheOrganizationLockWhenInitializationFails() throws Exception {
        Shop shop = shopWith(FIVE);
        int[] rollbackCalls = {0};
        int[] closeCalls = {0};
        Connection raw = dataSource.getConnection();
        try {
            Connection observed = observedConnection(raw, rollbackCalls, closeCalls);
            Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
                    () -> new LocationArchive(observed, shop.org(), UUID.randomUUID()));
            assertThat(failure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("owner mutation target is missing");
            assertThat(rollbackCalls[0]).isEqualTo(1);
            assertThat(closeCalls[0]).isEqualTo(1);
            assertThat(raw.isClosed()).isTrue();
            System.out.println("D2F02 rollbackCalls=" + rollbackCalls[0]
                    + " closeCalls=" + closeCalls[0]
                    + " primary=" + failure.getClass().getSimpleName()
                    + ":" + failure.getMessage()
                    + " suppressed=" + failure.getSuppressed().length);
        } finally {
            if (!raw.isClosed()) {
                raw.close();
            }
        }
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement statement = other.prepareStatement(
                    "select id from organizations.organization where id = ? for update")) {
                statement.setQueryTimeout(2);
                statement.setObject(1, shop.org());
                try (ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            other.rollback();
        }
    }

    private static Connection observedConnection(Connection delegate, int[] rollbackCalls, int[] closeCalls) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if ("rollback".equals(method.getName()) && (args == null || args.length == 0)) {
                        rollbackCalls[0]++;
                    }
                    if ("close".equals(method.getName()) && (args == null || args.length == 0)) {
                        closeCalls[0]++;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
    }

    @Test
    @Timeout(90)
    void lcr17ParallelSameKeyCommitsOnceThenReplays() throws Exception {
        Shop shop = shopWith(FIVE);
        UUID account = openAccount(shop);
        PointsPurchaseCommand command = buy(shop, "same-key", 200_000, 0);
        try (RowLock lock = new RowLock("select id from loyalty.account where id = ? for update", account)) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<PointsPurchaseResult> first = pool.submit(() -> purchases.recordPointsPurchase(command));
                waitUntil(() -> !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                assertThat(operations(shop)).isZero();
                Future<PointsPurchaseResult> second = pool.submit(() -> purchases.recordPointsPurchase(command));
                waitUntil(() -> blockers().size() >= 2, this::barrierEvidence);
                assertThat(blockedBy(lock.pid())).isNotEmpty();
                lock.release();
                PointsPurchaseResult left = first.get(30, TimeUnit.SECONDS);
                PointsPurchaseResult right = second.get(30, TimeUnit.SECONDS);
                assertThat(left.operationId()).isEqualTo(right.operationId());
                assertThat(left.responseSnapshot()).isEqualTo(right.responseSnapshot());
                assertThat(left.responseSnapshot()).isEqualTo(
                        json.readTree(text(operation(left.operationId()), "snapshot")));
                assertThat(left.balance()).isEqualTo(right.balance()).isEqualTo(100);
                assertThat(left.accountVersion()).isEqualTo(right.accountVersion()).isEqualTo(1);
                assertThat(text(operation(left.operationId()), "status")).isEqualTo("COMPLETED");
                assertThat(operations(shop)).isEqualTo(1);
                assertThat(ledger(shop)).hasSize(1);
                assertThat(sum(ledger(shop), "account_delta")).isEqualTo(100);
                assertThat(lotRemaining(jdbc.queryForObject(
                        "select id from loyalty.points_lot where organization_id = ?", UUID.class, shop.org())))
                        .isEqualTo(100);
                assertThat(outboxCount(shop)).isEqualTo(1);
                assertThat(accounts(shop)).isEqualTo(1);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void lcr18StoredPurchaseScopeStaysPointsWhenAnotherScopeUsesTheSameKey() {
        Shop shop = shopWith(FIVE);
        insertScoped(shop, IdempotencyScopes.PURCHASE_STAMPS, "shared");
        insertScoped(shop, IdempotencyScopes.REWARD_ONLY, "shared");
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "shared", 200_000, 0));
        assertThat(text(operation(result.operationId()), "idempotency_scope"))
                .isEqualTo(IdempotencyScopes.PURCHASE_POINTS);
        assertThat(jdbc.queryForList("""
                select idempotency_scope from loyalty.operation
                where organization_id = ? and idempotency_key = 'shared'
                order by idempotency_scope
                """, String.class, shop.org()))
                .containsExactly(
                        IdempotencyScopes.PURCHASE_POINTS,
                        IdempotencyScopes.PURCHASE_STAMPS,
                        IdempotencyScopes.REWARD_ONLY);
        assertThat(count("""
                select count(*) from loyalty.ledger_entry where organization_id = ? and operation_id = ?
                """, shop.org(), result.operationId())).isEqualTo(1);
    }

    @Test
    void lcr19AndLcr20LedgerSequenceMatchesProjectedBalanceAndVersion() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "sequence", 200_000, 0));
        List<Map<String, Object>> rows = ledger(shop);
        assertThat(numbers(rows, "account_sequence")).containsExactly(1L);
        assertThat(sum(rows, "account_delta")).isEqualTo(result.balance()).isEqualTo(100);
        assertThat(version(shop)).isEqualTo(rows.size());
        assertThat(result.accountVersion()).isEqualTo(1);
    }

    @Test
    void lcr22FefoSpendsEarlierExpiryThenLowerUuid() {
        Shop sameExpiry = shopWith(FULL);
        UUID sameAccount = openAccount(sameExpiry);
        OffsetDateTime same = later("10 days");
        UUID left = addLot(sameExpiry, sameAccount, 5, same);
        UUID right = addLot(sameExpiry, sameAccount, 5, same);
        purchases.recordPointsPurchase(buy(sameExpiry, "uuid-order", 100, 1));
        UUID expected = jdbc.queryForObject("""
                select id from loyalty.points_lot
                where account_id = ?
                order by expires_at, id
                limit 1
                """, UUID.class, sameAccount);
        UUID spent = jdbc.queryForObject("""
                select points_lot_id from loyalty.ledger_entry
                where organization_id = ? and entry_type = 'POINTS_SPEND'
                """, UUID.class, sameExpiry.org());
        assertThat(spent).isEqualTo(expected);
        assertThat(spent).isIn(left, right);
        assertThat(lotRemaining(expected)).isEqualTo(4);
        UUID other = expected.equals(left) ? right : left;
        assertThat(lotRemaining(other)).isEqualTo(5);

        Shop ordered = shopWith(FULL);
        UUID account = openAccount(ordered);
        UUID early = addLot(ordered, account, 30, later("5 days"));
        UUID late = addLot(ordered, account, 50, later("20 days"));
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(ordered, "expiry-order", 4_000, 40));
        List<Map<String, Object>> spends = jdbc.queryForList("""
                select points_lot_id, account_delta, lot_delta, account_sequence
                from loyalty.ledger_entry
                where organization_id = ? and entry_type = 'POINTS_SPEND'
                order by account_sequence
                """, ordered.org());
        assertThat(spends).hasSize(2);
        assertThat(uuid(spends.get(0), "points_lot_id")).isEqualTo(early);
        assertThat(number(spends.get(0), "account_delta")).isEqualTo(-30);
        assertThat(number(spends.get(0), "lot_delta")).isEqualTo(-30);
        assertThat(uuid(spends.get(1), "points_lot_id")).isEqualTo(late);
        assertThat(number(spends.get(1), "account_delta")).isEqualTo(-10);
        assertThat(number(spends.get(1), "lot_delta")).isEqualTo(-10);
        assertThat(lotRemaining(early)).isZero();
        assertThat(lotRemaining(late)).isEqualTo(40);
        assertThat(lotState(early)).isEqualTo("ACTIVE");
        assertThat(result.cashKopeks()).isZero();
        assertThat(result.pointsEarned()).isZero();
        assertThat(result.balance()).isEqualTo(40);
        assertThat(lots(ordered)).isEqualTo(2);
    }

    @Test
    void lcr23AndLcr24EarnedLotIsCreditedAfterSpendAndCannotFundIt() {
        Shop shop = shopWith(FIVE);
        UUID account = openAccount(shop);
        UUID prior = addLot(shop, account, 100, later("30 days"));
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "fresh", 50_000, 100));
        UUID earned = jdbc.queryForObject("""
                select id from loyalty.points_lot where origin_operation_id = ?
                """, UUID.class, result.operationId());
        assertThat(earned).isNotEqualTo(prior);
        assertThat(lotRemaining(earned)).isEqualTo(20);
        assertThat(originalQuantity(earned)).isEqualTo(20);
        assertThat(count("""
                select count(*) from loyalty.ledger_entry
                where points_lot_id = ? and entry_type = 'POINTS_SPEND'
                """, earned)).isZero();
        long lifetimeSeconds = jdbc.queryForObject("""
                select extract(epoch from (l.expires_at - o.committed_at))::bigint
                from loyalty.points_lot l
                join loyalty.operation o on o.id = l.origin_operation_id
                where l.id = ?
                """, Long.class, earned);
        assertThat(lifetimeSeconds).isBetween(180L * 86_400 - 60, 180L * 86_400);

        Shop thin = shopWith(FIVE);
        UUID thinAccount = openAccount(thin);
        addLot(thin, thinAccount, 10, later("30 days"));
        assertThatThrownBy(() -> purchases.recordPointsPurchase(buy(thin, "cannot-borrow", 50_000, 15)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        assertThat(balance(thin)).isEqualTo(10);
        assertThat(lots(thin)).isEqualTo(1);
        assertThat(count("""
                select count(*) from loyalty.operation
                where organization_id = ? and kind = 'PURCHASE'
                """, thin.org())).isZero();
    }

    @Test
    void lcr25FullPointsPaymentKeepsPurchaseKindAndEarnsNothing() {
        Shop shop = shopWith(FULL);
        UUID account = openAccount(shop);
        addLot(shop, account, 100, later("30 days"));
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "paid-by-points", 10_000, 100));
        assertFinancial(shop, result, "PURCHASE", 0, 2, 0, 0);
        assertThat(result.cashKopeks()).isZero();
        assertThat(result.pointsEarned()).isZero();
        assertThat(lots(shop)).isEqualTo(1);
        assertThat(lotRemaining(jdbc.queryForObject(
                "select id from loyalty.points_lot where organization_id = ?", UUID.class, shop.org()))).isZero();
        assertThat(count("""
                select count(*) from loyalty.ledger_entry
                where organization_id = ? and entry_type = 'POINTS_EARN' and operation_id = ?
                """, shop.org(), result.operationId())).isZero();
    }

    @Test
    void lcr26RedemptionBoundsAndOverflowLeaveNoRows() {
        Shop shop = shopWith(TIGHT);
        UUID account = openAccount(shop);
        addLot(shop, account, 20, later("30 days"));
        PointsPurchaseResult allowed = purchases.recordPointsPurchase(buy(shop, "boundary", 100_000, 10));
        assertThat(allowed.pointsRedeemed()).isEqualTo(10);
        long balanceAfterBoundary = balance(shop);
        assertFailureDoesNothing(shop, buy(shop, "over-percent", 100_000, 11), LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        assertThat(balance(shop)).isEqualTo(balanceAfterBoundary);

        Shop overflow = shopWith(FULL);
        assertFailureDoesNothing(
                overflow, buy(overflow, "overflow", Long.MAX_VALUE, Long.MAX_VALUE),
                LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
        assertThat(accounts(overflow)).isZero();
        assertFailureDoesNothing(overflow, buy(overflow, "face-value", 100, 2), LoyaltyErrorCode.REDEMPTION_LIMIT_EXCEEDED);
    }

    @Test
    void lcr27HalfUpPurchasesRoundAtTheIntegerBoundary() {
        Shop down = shopWith(ONE);
        PointsPurchaseResult zero = purchases.recordPointsPurchase(buy(down, "half-down", 4_900, 0));
        assertThat(zero.pointsEarned()).isZero();
        assertThat(zero.cashKopeks()).isEqualTo(4_900);
        assertThat(lots(down)).isZero();
        assertThat(ledger(down)).isEmpty();
        assertThat(outboxCount(down)).isEqualTo(1);

        Shop up = shopWith(ONE);
        PointsPurchaseResult one = purchases.recordPointsPurchase(buy(up, "half-up", 5_000, 0));
        assertThat(one.pointsEarned()).isEqualTo(1);
        assertThat(one.balance()).isEqualTo(1);
        assertThat(lots(up)).isEqualTo(1);
        assertThat(lotRemaining(jdbc.queryForObject(
                "select id from loyalty.points_lot where organization_id = ?", UUID.class, up.org()))).isEqualTo(1);
    }

    @Test
    @Timeout(90)
    void lcr28WaitingTransactionCannotSpendLotThatExpiresBeforeAccountLock() throws Exception {
        Shop shop = shopWith(FULL);
        Seed seed = inTx(() -> {
            UUID account = openAccount(shop);
            OffsetDateTime expiresAt = jdbc.queryForObject(
                    "select clock_timestamp() + interval '10 seconds'", OffsetDateTime.class);
            UUID lot = addLot(shop, account, 50, expiresAt);
            return new Seed(account, lot, expiresAt);
        });
        String sessionTimeoutsBefore = sessionTimeouts();
        PointsPurchaseExecutor extendedWait = purchaseWithExtendedLockWait();
        try (RowLock lock = new RowLock("select id from loyalty.account where id = ? for update", seed.accountId())) {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<PointsPurchaseResult> waiting = pool.submit(() ->
                        extendedWait.recordPointsPurchase(buy(shop, "too-late", 5_000, 50)));
                waitUntil(() -> waitingBeforeExpiry(lock.pid(), seed.expiresAt()), () -> """
                        expected a purchase transaction blocked on the account lock before expires_at.
                        %s
                        expires_at=%s
                        """.formatted(barrierEvidence(), seed.expiresAt()), 25);
                System.out.println("E01_BEFORE_DEADLINE " + barrierEvidence() + " expires_at=" + seed.expiresAt());
                waitUntil(() -> crossedExpiryWhileBlocked(lock.pid(), seed.expiresAt()), () -> """
                        expected the same account-lock wait to continue after expires_at.
                        %s
                        expires_at=%s
                        """.formatted(barrierEvidence(), seed.expiresAt()), 25);
                System.out.println("E01_AFTER_DEADLINE " + barrierEvidence() + " expires_at=" + seed.expiresAt());
                lock.release();
                Throwable failure = failureOf(waiting);
                assertThat(failure)
                        .isInstanceOf(LoyaltyFailure.class)
                        .extracting(error -> ((LoyaltyFailure) error).code())
                        .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
        assertThat(lotState(seed.lotId())).isEqualTo("ACTIVE");
        assertThat(lotRemaining(seed.lotId())).isEqualTo(50);
        assertThat(balance(shop)).isEqualTo(50);
        assertThat(version(shop)).isEqualTo(1);
        assertThat(count("""
                select count(*) from loyalty.operation
                where organization_id = ? and kind in ('PURCHASE', 'EXPIRE')
                """, shop.org())).isZero();
        assertThat(outboxCount(shop)).isZero();
        assertThat(ledger(shop)).hasSize(1);
        assertThat(sessionTimeouts()).isEqualTo(sessionTimeoutsBefore);
    }

    @Test
    void lcr29ExpireWritesItsOwnOperationLedgerAndOutbox() {
        Shop shop = shopWith(FIVE);
        Historical history = inTx(() -> {
            UUID account = openAccount(shop);
            OffsetDateTime older = past("21 days");
            OffsetDateTime newer = past("14 days");
            UUID empty = directLot(shop, account, 1, 0, past("7 days"));
            creditWithoutLot(shop, account, 65, 1);
            UUID first = directLot(shop, account, 40, 40, older);
            UUID second = directLot(shop, account, 25, 25, newer);
            return new Historical(first, older, second, newer, empty);
        });
        OffsetDateTime before = dbNow();
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "after-expiry", 200_000, 0));
        OffsetDateTime after = dbNow();

        List<Map<String, Object>> expires = jdbc.queryForList("""
                select id, status, actor_user_id, location_id, idempotency_scope, idempotency_key, committed_at
                from loyalty.operation
                where organization_id = ? and kind = 'EXPIRE'
                order by committed_at, id
                """, shop.org());
        assertThat(expires).hasSize(2);
        assertThat(expires).allSatisfy(row -> {
            assertThat(text(row, "status")).isEqualTo("COMPLETED");
            assertThat(row.get("actor_user_id")).isNull();
            assertThat(row.get("location_id")).isNull();
            assertThat(text(row, "idempotency_scope")).isEqualTo(IdempotencyScopes.EXPIRE_LOT);
            OffsetDateTime committedAt = offset(row, "committed_at");
            assertThat(committedAt).isBetween(before, after);
        });
        Map<String, Object> olderExpire = expires.stream()
                .filter(row -> history.first().toString().equals(text(row, "idempotency_key")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> newerExpire = expires.stream()
                .filter(row -> history.second().toString().equals(text(row, "idempotency_key")))
                .findFirst()
                .orElseThrow();
        assertThat(offset(olderExpire, "committed_at").toInstant()).isNotEqualTo(history.older().toInstant());
        assertThat(offset(newerExpire, "committed_at").toInstant()).isNotEqualTo(history.newer().toInstant());
        assertThat(lotExpires(history.first()).toInstant()).isEqualTo(history.older().toInstant());
        assertThat(lotExpires(history.second()).toInstant()).isEqualTo(history.newer().toInstant());
        assertExpireLedger(uuid(olderExpire, "id"), history.first(), -40, 2);
        assertExpireLedger(uuid(newerExpire, "id"), history.second(), -25, 3);
        assertThat(lotState(history.first())).isEqualTo("EXPIRED");
        assertThat(lotState(history.second())).isEqualTo("EXPIRED");
        assertThat(lotRemaining(history.first())).isZero();
        assertThat(lotRemaining(history.second())).isZero();
        assertThat(lotState(history.empty())).isEqualTo("EXPIRED");
        assertThat(lotRemaining(history.empty())).isZero();
        assertThat(count("""
                select count(*) from loyalty.operation where idempotency_key = ?
                """, history.empty().toString())).isZero();
        assertOutbox(uuid(olderExpire, "id"), "EXPIRE", 2, 25, 0, 0, 40);
        assertOutbox(uuid(newerExpire, "id"), "EXPIRE", 3, 0, 0, 0, 25);
        assertThat(result.pointsEarned()).isEqualTo(100);
        assertThat(result.balance()).isEqualTo(100);
        assertThat(result.accountVersion()).isEqualTo(4);
        assertThat(balance(shop)).isEqualTo(100);
        assertThat(version(shop)).isEqualTo(4);
        assertThat(sum(ledger(shop), "account_delta")).isEqualTo(100);
        assertThat(outboxCount(shop)).isEqualTo(3);

        purchases.recordPointsPurchase(buy(shop, "again", 200_000, 0));
        assertThat(count("""
                select count(*) from loyalty.operation where organization_id = ? and kind = 'EXPIRE'
                """, shop.org())).isEqualTo(2);
        assertThat(count("""
                select count(*) from loyalty.ledger_entry
                where organization_id = ? and entry_type = 'POINTS_EXPIRE'
                """, shop.org())).isEqualTo(2);
        assertThat(balance(shop)).isEqualTo(200);
        assertThat(version(shop)).isEqualTo(5);
        assertThat(lotState(history.first())).isEqualTo("EXPIRED");
        assertThat(lotRemaining(history.first())).isZero();
    }

    @Test
    void lcr30FailedPurchaseRollsBackExpiryPerformedInsideIt() {
        Shop shop = shopWith(FULL);
        Seed expired = inTx(() -> {
            UUID account = openAccount(shop);
            OffsetDateTime expiresAt = jdbc.queryForObject(
                    "select clock_timestamp() + interval '1 second'", OffsetDateTime.class);
            UUID lot = addLot(shop, account, 30, expiresAt);
            UUID live = addLot(shop, account, 20, later("30 days"));
            return new Seed(account, lot, expiresAt, live);
        });
        waitUntilDue(expired.expiresAt());
        long versionBefore = version(shop);
        assertThatThrownBy(() -> purchases.recordPointsPurchase(buy(shop, "rolls-expiry-back", 4_000, 40)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        assertThat(lotState(expired.lotId())).isEqualTo("ACTIVE");
        assertThat(lotRemaining(expired.lotId())).isEqualTo(30);
        assertThat(lotState(expired.liveLotId())).isEqualTo("ACTIVE");
        assertThat(lotRemaining(expired.liveLotId())).isEqualTo(20);
        assertThat(balance(shop)).isEqualTo(50);
        assertThat(version(shop)).isEqualTo(versionBefore).isEqualTo(2);
        assertThat(count("""
                select count(*) from loyalty.operation where organization_id = ? and kind = 'EXPIRE'
                """, shop.org())).isZero();
        assertThat(count("""
                select count(*) from loyalty.operation where organization_id = ? and kind = 'PURCHASE'
                """, shop.org())).isZero();
        assertThat(outboxCount(shop)).isZero();
        assertThat(ledger(shop)).hasSize(2);
    }

    @Test
    void lcr31ZeroEarnCreatesNoLotAndEmptySpendIsRejected() {
        Shop zero = shopWith(FIVE);
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(zero, "zero-earn", 100, 0));
        assertFinancial(zero, result, "PURCHASE", 0, 0, 100, 0);
        assertThat(lots(zero)).isZero();
        assertThat(ledger(zero)).isEmpty();
        assertThat(outboxCount(zero)).isEqualTo(1);
        assertThat(operations(zero)).isEqualTo(1);

        Shop empty = shopWith(FULL);
        assertFailureDoesNothing(empty, buy(empty, "empty-spend", 10_000, 1), LoyaltyErrorCode.INSUFFICIENT_POINTS);
        assertThat(accounts(empty)).isZero();
    }

    @Test
    void lcr32NegativeDebtAndLotMismatchAbortWithoutRepair() {
        Shop debt = shopWith(FIVE);
        inTx(() -> {
            UUID account = openAccount(debt);
            UUID origin = adjust(debt);
            jdbc.update("""
                    insert into loyalty.ledger_entry (
                        organization_id, membership_id, operation_id, account_id, entry_type,
                        nominal_quantity, account_delta, account_sequence)
                    values (?, ?, ?, ?, 'POINTS_DEBT_CREATE', 5, -5, 1)
                    """, debt.org(), debt.membership(), origin, account);
        });
        assertThat(balance(debt)).isEqualTo(-5);
        assertFailureDoesNothing(debt, buy(debt, "debt", 50_000, 0), LoyaltyErrorCode.ACCOUNT_DEBT_NOT_SUPPORTED);
        assertThat(balance(debt)).isEqualTo(-5);
        assertThat(version(debt)).isEqualTo(1);
        assertThat(lots(debt)).isZero();

        Shop mismatch = shopWith(FIVE);
        inTx(() -> {
            UUID account = openAccount(mismatch);
            addLot(mismatch, account, 10, later("30 days"));
            UUID extra = adjust(mismatch);
            jdbc.update("""
                    insert into loyalty.ledger_entry (
                        organization_id, membership_id, operation_id, account_id, entry_type,
                        nominal_quantity, account_delta, account_sequence)
                    values (?, ?, ?, ?, 'POINTS_DEBT_RELEASE', 3, 3, 2)
                    """, mismatch.org(), mismatch.membership(), extra, account);
        });
        assertThat(balance(mismatch)).isEqualTo(13);
        assertFailureDoesNothing(
                mismatch, buy(mismatch, "mismatch", 50_000, 0), LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        assertThat(balance(mismatch)).isEqualTo(13);
        assertThat(version(mismatch)).isEqualTo(2);
        assertThat(sum(ledger(mismatch), "account_delta")).isEqualTo(13);

        Shop belowLots = shopWith(FIVE);
        inTx(() -> {
            UUID account = openAccount(belowLots);
            addLot(belowLots, account, 10, later("30 days"));
            creditWithoutLot(belowLots, account, -3, 2);
        });
        assertThat(balance(belowLots)).isEqualTo(7);
        assertFailureDoesNothing(
                belowLots, buy(belowLots, "below-lots", 50_000, 0), LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        assertThat(balance(belowLots)).isEqualTo(7);
        assertThat(version(belowLots)).isEqualTo(2);
        assertThat(lotRemaining(onlyLot(belowLots))).isEqualTo(10);

        Shop negativeWithLots = shopWith(FIVE);
        inTx(() -> {
            UUID account = openAccount(negativeWithLots);
            addLot(negativeWithLots, account, 10, later("30 days"));
            UUID origin = adjust(negativeWithLots);
            jdbc.update("""
                    insert into loyalty.ledger_entry (
                        organization_id, membership_id, operation_id, account_id, entry_type,
                        nominal_quantity, account_delta, account_sequence)
                    values (?, ?, ?, ?, 'POINTS_DEBT_CREATE', 15, -15, 2)
                    """, negativeWithLots.org(), negativeWithLots.membership(), origin, account);
        });
        assertThat(balance(negativeWithLots)).isEqualTo(-5);
        assertFailureDoesNothing(
                negativeWithLots, buy(negativeWithLots, "negative-with-lots", 50_000, 0),
                LoyaltyErrorCode.ACCOUNT_DEBT_NOT_SUPPORTED);
        assertThat(balance(negativeWithLots)).isEqualTo(-5);
        assertThat(version(negativeWithLots)).isEqualTo(2);
        assertThat(lotRemaining(onlyLot(negativeWithLots))).isEqualTo(10);
        assertThat(lotState(onlyLot(negativeWithLots))).isEqualTo("ACTIVE");
    }

    @Test
    void lcr45RealOutboxChecksAcceptThePurchaseEventAndRejectPascalCase() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseResult result = purchases.recordPointsPurchase(buy(shop, "outbox", 200_000, 0));
        Map<String, Object> event = assertOutbox(result.operationId(), "PURCHASE", 1, 100, 0, 100, 0);
        assertThat(event.get("published_at")).isNull();
        JsonNode payload = json.readTree(text(event, "payload"));
        assertThat(payload.isObject()).isTrue();
        assertThat(payload.get("rewardIds").isArray()).isTrue();
        assertThat(payload.get("rewardIds")).isEmpty();
        assertThat(payload.has("phone")).isFalse();
        assertThat(text(event, "payload")).doesNotContain(PASSWORD_HASH).doesNotContain("phone");
        UUID expectedEvent = UUID.nameUUIDFromBytes(
                ("loyalty:event:v1:" + result.operationId()).getBytes(StandardCharsets.UTF_8));
        assertThat(uuid(event, "id")).isEqualTo(expectedEvent);

        int before = operations(shop);
        assertThatThrownBy(() -> inTx(() -> {
            UUID pending = jdbc.queryForObject("""
                    insert into loyalty.operation (organization_id, membership_id, kind, status)
                    values (?, ?, 'PURCHASE', 'PENDING')
                    returning id
                    """, UUID.class, shop.org(), shop.membership());
            outbox.append(new OutboxEventDraft(
                    UUID.randomUUID(),
                    shop.org(),
                    "loyalty",
                    "LoyaltyOperation",
                    pending,
                    "loyalty.operation.completed",
                    1,
                    json.createObjectNode(),
                    pending));
        })).isInstanceOf(OutboxDraftRejectedException.class);
        assertThat(operations(shop)).isEqualTo(before);
        assertThat(outboxCount(shop)).isEqualTo(1);

        assertThatThrownBy(() -> inTx(() -> {
            UUID pending = jdbc.queryForObject("""
                    insert into loyalty.operation (organization_id, membership_id, kind, status)
                    values (?, ?, 'PURCHASE', 'PENDING')
                    returning id
                    """, UUID.class, shop.org(), shop.membership());
            outbox.append(new OutboxEventDraft(
                    UUID.randomUUID(),
                    shop.org(),
                    "loyalty",
                    "loyalty.operation",
                    pending,
                    "Loyalty.Operation.Completed",
                    1,
                    json.createObjectNode(),
                    pending));
        })).isInstanceOf(OutboxDraftRejectedException.class)
                .hasMessageContaining("EVENT_TYPE");
        assertThat(operations(shop)).isEqualTo(before);
        assertThat(outboxCount(shop)).isEqualTo(1);
    }

    @Test
    void lcr45DatabaseCheckRejectsInvalidEventType() {
        Shop shop = shopWith(FIVE);
        int before = outboxCount(shop);
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> jdbc.update("""
                insert into infrastructure.outbox_event (
                    id, organization_id, producer, aggregate_type, aggregate_id, event_type, payload)
                values (?, ?, 'loyalty', 'loyalty.operation', ?, 'BadType', '{}'::jsonb)
                """, eventId, shop.org(), eventId))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .extracting(Pr005PointsPurchaseIT::sqlState)
                .isEqualTo("23514");
        assertThat(count("select count(*) from infrastructure.outbox_event where id = ?", eventId)).isZero();
        assertThat(outboxCount(shop)).isEqualTo(before);
    }

    @Test
    @Timeout(90)
    void lcr47TwoConcurrentSpendsOfEightyLeaveTwenty() throws Exception {
        Shop shop = shopWith(FULL);
        UUID account = openAccount(shop);
        addLot(shop, account, 100, later("30 days"));
        try (RowLock lock = new RowLock("select id from loyalty.account where id = ? for update", account)) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<PointsPurchaseResult> left = pool.submit(() ->
                        purchases.recordPointsPurchase(buy(shop, "spend-a", 8_000, 80)));
                Future<PointsPurchaseResult> right = pool.submit(() ->
                        purchases.recordPointsPurchase(buy(shop, "spend-b", 8_000, 80)));
                waitUntil(() -> blockers().stream().filter(row -> row.contains("loyalty.account")).count() >= 2
                        && !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                assertThat(balance(shop)).isEqualTo(100);
                lock.release();
                List<Object> outcomes = List.of(outcome(left), outcome(right));
                List<PointsPurchaseResult> wins = outcomes.stream()
                        .filter(PointsPurchaseResult.class::isInstance)
                        .map(PointsPurchaseResult.class::cast)
                        .toList();
                List<Throwable> failures = outcomes.stream()
                        .filter(Throwable.class::isInstance)
                        .map(Throwable.class::cast)
                        .toList();
                assertThat(wins).hasSize(1);
                assertThat(failures).hasSize(1);
                assertThat(wins.get(0).balance()).isEqualTo(20);
                assertThat(wins.get(0).pointsEarned()).isZero();
                assertThat(failures.get(0))
                        .isInstanceOf(LoyaltyFailure.class)
                        .extracting(error -> ((LoyaltyFailure) error).code())
                        .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
        assertThat(balance(shop)).isEqualTo(20);
        assertThat(version(shop)).isEqualTo(2);
        assertThat(count("""
                select count(*) from loyalty.ledger_entry
                where organization_id = ? and entry_type = 'POINTS_SPEND'
                """, shop.org())).isEqualTo(1);
        assertThat(count("""
                select count(*) from loyalty.operation
                where organization_id = ? and kind = 'PURCHASE' and status = 'COMPLETED'
                """, shop.org())).isEqualTo(1);
        assertThat(count("""
                select count(*) from loyalty.operation
                where organization_id = ? and status = 'PENDING'
                """, shop.org())).isZero();
        assertThat(outboxCount(shop)).isEqualTo(1);
        assertThat(lotRemaining(jdbc.queryForObject(
                "select id from loyalty.points_lot where organization_id = ?", UUID.class, shop.org()))).isEqualTo(20);
    }

    @Test
    void authorizationAndTenantChecksRunInsideTheWriteTransaction() {
        Shop disabled = shopWith(FIVE);
        jdbc.update(
                "update identity.staff_user set status = 'DISABLED', updated_at = clock_timestamp() where id = ?",
                disabled.staff());
        assertFailureDoesNothing(disabled, buy(disabled, "disabled", 50_000, 0), LoyaltyErrorCode.STAFF_NOT_ACTIVE);

        Shop home = shopWith(FIVE);
        Shop other = shopWith(FIVE);
        PointsPurchaseCommand crossTenant = new PointsPurchaseCommand(
                home.org(), other.location(), home.membership(), home.staff(), "cross-tenant", 50_000, 0);
        assertFailureDoesNothing(home, crossTenant, LoyaltyErrorCode.LOCATION_NOT_ACTIVE);

        Shop stamps = shopWith("{\"rulesSchemaVersion\":1,\"threshold\":5}", "STAMPS");
        assertFailureDoesNothing(stamps, buy(stamps, "stamps-mode", 50_000, 0), LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
    }

    @Test
    void pendingCommandRejectsRetryWithoutAnotherFinancialEffect() {
        Shop shop = shopWith(FIVE);
        PointsPurchaseCommand command = buy(shop, "pending", 50_000, 0);
        jdbc.update("""
                insert into loyalty.operation (
                    organization_id, membership_id, location_id, actor_user_id, kind, status,
                    gross_kopeks, idempotency_scope, idempotency_key, request_hash)
                values (?, ?, ?, ?, 'PURCHASE', 'PENDING', ?, ?, ?, ?)
                """, shop.org(), shop.membership(), shop.location(), shop.staff(), command.grossKopeks(),
                IdempotencyScopes.PURCHASE_POINTS, command.idempotencyKey(), CanonicalRequestHasher.hash(command));
        assertThatThrownBy(() -> purchases.recordPointsPurchase(command))
                .isInstanceOf(LoyaltyFailure.class)
                .hasMessage(LoyaltyErrorCode.RETRY_IN_PROGRESS.name());
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(text(jdbc.queryForMap("""
                select status from loyalty.operation where organization_id = ? and idempotency_key = 'pending'
                """, shop.org()), "status")).isEqualTo("PENDING");
        assertThat(ledger(shop)).isEmpty();
        assertThat(outboxCount(shop)).isZero();
        assertThat(accounts(shop)).isZero();
    }

    private void assertFailureDoesNothing(Shop shop, PointsPurchaseCommand command, LoyaltyErrorCode code) {
        int operationsBefore = operations(shop);
        int ledgerBefore = ledger(shop).size();
        int outboxBefore = outboxCount(shop);
        int accountsBefore = accounts(shop);
        Long balanceBefore = accountsBefore == 0 ? null : balance(shop);
        assertThatThrownBy(() -> purchases.recordPointsPurchase(command))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(code);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
        assertThat(ledger(shop)).hasSize(ledgerBefore);
        assertThat(outboxCount(shop)).isEqualTo(outboxBefore);
        assertThat(accounts(shop)).isEqualTo(accountsBefore);
        if (balanceBefore != null) {
            assertThat(balance(shop)).isEqualTo(balanceBefore);
        }
    }

    private void assertFinancial(
            Shop shop, PointsPurchaseResult result, String kind, long balance, long version, long cash, long earned) {
        Map<String, Object> row = operation(result.operationId());
        assertThat(text(row, "kind")).isEqualTo(kind);
        assertThat(text(row, "status")).isEqualTo("COMPLETED");
        assertThat(number(row, "gross_kopeks")).isEqualTo(result.grossKopeks());
        assertThat(number(row, "cash_kopeks")).isEqualTo(cash);
        assertThat(result.balance()).isEqualTo(balance);
        assertThat(result.accountVersion()).isEqualTo(version);
        assertThat(result.pointsEarned()).isEqualTo(earned);
        assertThat(balance(shop)).isEqualTo(balance);
        assertThat(this.version(shop)).isEqualTo(version);
        JsonNode snapshot = json.readTree(text(row, "snapshot"));
        assertThat(snapshot.get("operationId").stringValue()).isEqualTo(result.operationId().toString());
        assertThat(snapshot.get("balance").longValue()).isEqualTo(balance);
        assertThat(snapshot.get("accountVersion").longValue()).isEqualTo(version);
        assertThat(snapshot.get("cashKopeks").longValue()).isEqualTo(cash);
        assertThat(snapshot.get("pointsEarned").longValue()).isEqualTo(earned);
        assertThat(snapshot.get("organizationId").stringValue()).isEqualTo(shop.org().toString());
    }

    private Map<String, Object> assertOutbox(
            UUID operationId, String kind, long version, long balance, long redeemed, long earned, long expired) {
        Map<String, Object> event = jdbc.queryForMap("""
                select id, producer, aggregate_type, aggregate_id, event_type, schema_version,
                       payload::text as payload, correlation_id, published_at
                from infrastructure.outbox_event
                where aggregate_id = ?
                """, operationId);
        assertThat(text(event, "producer")).isEqualTo("loyalty");
        assertThat(text(event, "aggregate_type")).isEqualTo("loyalty.operation");
        assertThat(text(event, "event_type")).isEqualTo("loyalty.operation.completed");
        assertThat(number(event, "schema_version")).isEqualTo(1);
        assertThat(uuid(event, "aggregate_id")).isEqualTo(operationId);
        assertThat(uuid(event, "correlation_id")).isEqualTo(operationId);
        JsonNode payload = json.readTree(text(event, "payload"));
        assertThat(payload.get("kind").stringValue()).isEqualTo(kind);
        assertThat(payload.get("assetType").stringValue()).isEqualTo("POINTS");
        assertThat(payload.get("accountVersion").longValue()).isEqualTo(version);
        assertThat(payload.get("balance").longValue()).isEqualTo(balance);
        assertThat(payload.get("pointsRedeemed").longValue()).isEqualTo(redeemed);
        assertThat(payload.get("pointsEarned").longValue()).isEqualTo(earned);
        assertThat(payload.get("pointsExpired").longValue()).isEqualTo(expired);
        assertThat(payload.get("operationId").stringValue()).isEqualTo(operationId.toString());
        return event;
    }

    private Shop shopWith(String rules) {
        return shopWith(rules, "POINTS");
    }

    private Shop shopWith(String rules, String programType) {
        Shop shop = approvedShop();
        program(shop.org(), 1, programType, rules);
        return shop;
    }

    private PointsPurchaseCommand buy(Shop shop, String key, long gross, long points) {
        return new PointsPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), key, gross, points);
    }

    private UUID openAccount(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (?, ?, 'POINTS')
                returning id
                """, UUID.class, shop.org(), shop.membership());
    }

    private UUID addLot(Shop shop, UUID account, long amount, OffsetDateTime expiresAt) {
        long next = jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, account) + 1;
        UUID origin = adjust(shop);
        UUID lot = jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, ?, 0, ?, 'ACTIVE')
                returning id
                """, UUID.class, shop.org(), account, shop.membership(), origin, amount, expiresAt);
        jdbc.update("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, lot_delta, points_lot_id, account_sequence)
                values (?, ?, ?, ?, 'POINTS_EARN', ?, ?, ?, ?, ?)
                """, shop.org(), shop.membership(), origin, account, amount, amount, amount, lot, next);
        return lot;
    }

    private UUID adjust(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.operation (organization_id, membership_id, kind, status, committed_at)
                values (?, ?, 'ADJUST', 'COMPLETED', clock_timestamp())
                returning id
                """, UUID.class, shop.org(), shop.membership());
    }

    private OffsetDateTime later(String interval) {
        return jdbc.queryForObject("select clock_timestamp() + interval '" + interval + "'", OffsetDateTime.class);
    }

    private <T> T inTx(Supplier<T> work) {
        return LoyaltyTransactions.callerWriteTransaction(transactions).execute(status -> work.get());
    }

    private void inTx(Runnable work) {
        LoyaltyTransactions.callerWriteTransaction(transactions).executeWithoutResult(status -> work.run());
    }

    private PointsPurchaseExecutor purchaseWithExtendedLockWait() {
        dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader widened =
                (organizationId, locationId, membershipId, staffUserId) -> {
                    jdbcClient.sql("select set_config('lock_timeout', '30000ms', true)").query(String.class).single();
                    jdbcClient.sql("select set_config('statement_timeout', '45000ms', true)").query(String.class).single();
                    eligibility.assertEligible(organizationId, locationId, membershipId, staffUserId);
                };
        return new JdbcPointsPurchaseExecutor(
                transactions, jdbcClient, widened, programs, outbox, json);
    }

    private String sessionTimeouts() {
        return jdbc.queryForObject(
                "select current_setting('lock_timeout') || '/' || current_setting('statement_timeout')",
                String.class);
    }

    private void waitUntilDue(OffsetDateTime deadline) {
        waitUntil(() -> count("select case when clock_timestamp() > ? then 1 else 0 end", deadline) == 1,
                () -> "deadline did not pass: " + deadline);
    }

    private boolean waitingBeforeExpiry(int holderPid, OffsetDateTime expiresAt) {
        Integer waiting = jdbc.queryForObject("""
                select count(*)::int
                from pg_stat_activity
                where ? = any(pg_blocking_pids(pid))
                  and xact_start < ?
                  and clock_timestamp() < ?
                """, Integer.class, holderPid, expiresAt, expiresAt);
        return waiting != null && waiting > 0;
    }

    private boolean crossedExpiryWhileBlocked(int holderPid, OffsetDateTime expiresAt) {
        Integer waiting = jdbc.queryForObject("""
                select count(*)::int
                from pg_stat_activity
                where ? = any(pg_blocking_pids(pid))
                  and xact_start < ?
                  and clock_timestamp() > ?
                """, Integer.class, holderPid, expiresAt, expiresAt);
        return waiting != null && waiting > 0;
    }

    private void waitUntil(BooleanSupplier condition, Supplier<String> detail) {
        waitUntil(condition, detail, 20);
    }

    private void waitUntil(BooleanSupplier condition, Supplier<String> detail, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
        throw new AssertionError(detail.get());
    }

    private List<String> blockers() {
        return jdbc.queryForList("""
                select pid::text || ' blocked-by ' || pg_blocking_pids(pid)::text
                       || ' xact ' || coalesce(xact_start::text, '')
                       || ' query ' || left(regexp_replace(query, '\\s+', ' ', 'g'), 160)
                from pg_stat_activity
                where pid <> pg_backend_pid()
                  and cardinality(pg_blocking_pids(pid)) > 0
                """, String.class);
    }

    private List<String> blockedBy(int pid) {
        String token = Integer.toString(pid);
        List<String> matched = new ArrayList<>();
        for (String row : blockers()) {
            if (row.contains("{" + token + "}")
                    || row.contains("{" + token + ",")
                    || row.contains("," + token + ",")
                    || row.contains("," + token + "}")) {
                matched.add(row);
            }
        }
        return matched;
    }

    private String barrierEvidence() {
        List<String> rows = blockers();
        return rows.isEmpty() ? "no blocked backends" : String.join("\n", rows);
    }

    private static Object outcome(Future<PointsPurchaseResult> future) throws Exception {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            return ex.getCause();
        }
    }

    private static Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.get(30, TimeUnit.SECONDS);
            throw new AssertionError("waiting purchase committed");
        } catch (ExecutionException ex) {
            return ex.getCause();
        }
    }

    private Map<String, Object> operation(UUID id) {
        return jdbc.queryForMap("""
                select kind, status, gross_kopeks, cash_kopeks, idempotency_scope, response_snapshot::text as snapshot
                from loyalty.operation where id = ?
                """, id);
    }

    private List<Map<String, Object>> ledger(Shop shop) {
        return jdbc.queryForList("""
                select entry_type, account_delta, lot_delta, points_lot_id, account_sequence
                from loyalty.ledger_entry
                where organization_id = ?
                order by account_sequence
                """, shop.org());
    }

    private int operations(Shop shop) {
        return count("select count(*) from loyalty.operation where organization_id = ?", shop.org());
    }

    private int accounts(Shop shop) {
        return count("""
                select count(*) from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'POINTS'
                """, shop.org(), shop.membership());
    }

    private int lots(Shop shop) {
        return count("select count(*) from loyalty.points_lot where organization_id = ?", shop.org());
    }

    private int outboxCount(Shop shop) {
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

    private long lotRemaining(UUID lot) {
        return jdbc.queryForObject("select remaining_quantity from loyalty.points_lot where id = ?", Long.class, lot);
    }

    private long originalQuantity(UUID lot) {
        return jdbc.queryForObject("select original_quantity from loyalty.points_lot where id = ?", Long.class, lot);
    }

    private String lotState(UUID lot) {
        return jdbc.queryForObject("select state from loyalty.points_lot where id = ?", String.class, lot);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private static long number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }

    private static List<Long> numbers(List<Map<String, Object>> rows, String column) {
        List<Long> values = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            values.add(number(row, column));
        }
        return values;
    }

    private static long sum(List<Map<String, Object>> rows, String column) {
        long total = 0;
        for (Map<String, Object> row : rows) {
            total += number(row, column);
        }
        return total;
    }

    private static String text(Map<String, Object> row, String column) {
        return String.valueOf(row.get(column));
    }

    private static UUID uuid(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value instanceof UUID id ? id : UUID.fromString(value.toString());
    }

    private Shop approvedShop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "a" + suffix, PASSWORD_HASH);
        UUID org = jdbc.queryForObject("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values ('7707083893', 'Legal', 'Display', 'Contact', ?, 'Europe/Moscow', ?)
                returning id
                """, UUID.class, suffix + "@b.test", staff);
        jdbc.update("""
                update organizations.organization
                set approval_status = 'APPROVED', approved_by = ?, approved_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, staff, org);
        UUID location = jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Shop', 'Street 1', 'ACTIVE')
                returning id
                """, UUID.class, org);
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
        UUID membership = jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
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
        return new Shop(org, staff, customer, membership, location);
    }

    private UUID program(UUID org, int version, String type, String rules) {
        return jdbc.queryForObject("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, ?, ?, cast(? as jsonb))
                returning id
                """, UUID.class, org, version, type, rules);
    }

    private final class LocationArchive implements AutoCloseable {
        private Connection connection;
        private int pid;
        private boolean open;

        private LocationArchive(UUID organizationId, UUID locationId) throws SQLException {
            this(dataSource.getConnection(), organizationId, locationId);
        }

        private LocationArchive(Connection opened, UUID organizationId, UUID locationId) throws SQLException {
            try {
                opened.setAutoCommit(false);
                this.connection = opened;
                this.pid = backendPid(opened);
                query("select id from organizations.organization where id = ? for update", organizationId);
                query("""
                        select lifecycle_status from organizations.location
                        where organization_id = ? and id = ? for update
                        """, organizationId, locationId);
                update("""
                        update organizations.location
                        set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(),
                            updated_at = clock_timestamp(), version = version + 1
                        where organization_id = ? and id = ?
                        """, organizationId, locationId);
                query("""
                        select staff_user_id from organizations.location_assignment
                        where organization_id = ? and location_id = ? and status = 'ACTIVE'
                        for update
                        """, organizationId, locationId);
                update("""
                        update organizations.location_assignment
                        set status = 'INACTIVE', deactivated_at = clock_timestamp()
                        where organization_id = ? and location_id = ? and status = 'ACTIVE'
                        """, organizationId, locationId);
                this.open = true;
            } catch (Throwable failure) {
                discard(opened, failure);
                this.open = false;
                this.connection = null;
                throw failure;
            }
        }

        private static int backendPid(Connection opened) throws SQLException {
            try (PreparedStatement statement = opened.prepareStatement("select pg_backend_pid()")) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getInt(1);
                }
            }
        }

        private static void discard(Connection opened, Throwable failure) {
            try {
                if (!opened.isClosed()) {
                    opened.rollback();
                }
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            try {
                if (!opened.isClosed()) {
                    opened.close();
                }
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        private int pid() {
            return pid;
        }

        private void query(String sql, UUID... ids) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (int index = 0; index < ids.length; index++) {
                    statement.setObject(index + 1, ids[index]);
                }
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("owner mutation target is missing");
                    }
                }
            }
        }

        private void update(String sql, UUID organizationId, UUID locationId) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, organizationId);
                statement.setObject(2, locationId);
                if (statement.executeUpdate() < 1) {
                    throw new IllegalStateException("owner mutation updated no rows");
                }
            }
        }

        private void commit() throws SQLException {
            connection.commit();
            open = false;
        }

        @Override
        public void close() throws SQLException {
            if (open) {
                connection.rollback();
                open = false;
            }
            connection.close();
        }
    }

    private final class RowLock implements AutoCloseable {
        private final Connection connection;
        private final int pid;
        private boolean open = true;

        private RowLock(String sql, UUID id) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    pid = rows.getInt(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, id);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("lock target is missing");
                    }
                }
            }
        }

        private int pid() {
            return pid;
        }

        private void release() throws SQLException {
            if (open) {
                connection.commit();
                open = false;
            }
        }

        @Override
        public void close() throws SQLException {
            if (open) {
                connection.rollback();
                open = false;
            }
            connection.close();
        }
    }

    private void assertReused(Shop shop, PointsPurchaseCommand command, PointsPurchaseResult original) {
        PointsFinancialState before = pointsFinancialState(shop);
        System.out.println("WP6_BEFORE key=" + command.idempotencyKey()
                + " gross=" + command.grossKopeks()
                + " points=" + command.pointsToRedeem()
                + " membership=" + command.membershipId()
                + " staff=" + command.staffUserId()
                + " location=" + command.locationId()
                + " lots=" + before.lots().size()
                + " ledger=" + before.ledger().size()
                + " operations=" + before.operations().size()
                + " outbox=" + before.outbox().size());
        assertThatThrownBy(() -> purchases.recordPointsPurchase(command))
                .isInstanceOf(LoyaltyFailure.class)
                .hasMessage(LoyaltyErrorCode.IDEMPOTENCY_KEY_REUSED.name())
                .hasNoCause()
                .satisfies(error -> {
                    String text = error.toString();
                    assertThat(text).doesNotContain(original.operationId().toString());
                    assertThat(text).doesNotContain(original.responseSnapshot().toString());
                });
        PointsFinancialState after = pointsFinancialState(shop);
        assertThat(after).isEqualTo(before);
        System.out.println("WP6_AFTER unchanged " + after.lots().stream()
                .map(row -> row.get("id") + " remaining=" + row.get("remaining_quantity")
                        + " state=" + row.get("state"))
                .toList());
    }

    private PointsFinancialState pointsFinancialState(Shop shop) {
        return new PointsFinancialState(
                readPointsRows("""
                        select id, organization_id, membership_id, asset_type, balance, version, created_at
                        from loyalty.account
                        where organization_id = ?
                        order by membership_id, asset_type, id
                        """, shop.org()),
                readPointsRows("""
                        select id, organization_id, account_id, membership_id, origin_operation_id,
                               original_quantity, remaining_quantity, expires_at, state, created_at
                        from loyalty.points_lot
                        where organization_id = ?
                        order by account_id, id
                        """, shop.org()),
                readPointsRows("""
                        select id, organization_id, membership_id, operation_id, account_id, entry_type,
                               nominal_quantity, account_delta, lot_delta, points_lot_id, stamp_cycle_id,
                               reward_id, reverses_entry_id, related_entry_id, account_sequence, created_at
                        from loyalty.ledger_entry
                        where organization_id = ?
                        order by account_id, account_sequence, id
                        """, shop.org()),
                readPointsRows("""
                        select id, organization_id, membership_id, location_id, actor_user_id, program_version_id,
                               kind, status, gross_kopeks, cash_kopeks, original_operation_id, cancel_reason,
                               idempotency_scope, idempotency_key, request_hash,
                               response_snapshot::text as response_snapshot, committed_at, created_at
                        from loyalty.operation
                        where organization_id = ?
                        order by id
                        """, shop.org()),
                readPointsRows("""
                        select id, organization_id, producer, aggregate_type, aggregate_id, event_type,
                               schema_version, payload::text as payload, correlation_id, published_at, created_at
                        from infrastructure.outbox_event
                        where organization_id = ?
                        order by id
                        """, shop.org()));
    }

    private List<Map<String, Object>> readPointsRows(String sql, UUID organizationId) {
        return jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            int columns = rs.getMetaData().getColumnCount();
            for (int index = 1; index <= columns; index++) {
                row.put(rs.getMetaData().getColumnLabel(index), stablePoint(rs.getObject(index)));
            }
            return row;
        }, organizationId);
    }

    private static Object stablePoint(Object value) {
        if (value instanceof byte[] bytes) {
            return java.util.HexFormat.of().formatHex(bytes);
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant().toString();
        }
        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.toInstant().toString();
        }
        return value;
    }

    private void insertScoped(Shop shop, String scope, String key) {
        jdbc.update("""
                insert into loyalty.operation (
                    organization_id, membership_id, kind, status, committed_at,
                    idempotency_scope, idempotency_key, request_hash)
                values (?, ?, ?, 'COMPLETED', clock_timestamp(), ?, ?, ?)
                """, shop.org(), shop.membership(),
                IdempotencyScopes.REWARD_ONLY.equals(scope) ? "REWARD_ONLY" : "PURCHASE",
                scope, key, new byte[32]);
    }

    private UUID anotherMembership(Shop shop) {
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
        return jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
                """, UUID.class, shop.org(), customer);
    }

    private UUID anotherBarista(Shop shop) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "b" + suffix, PASSWORD_HASH);
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, shop.org(), staff);
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, shop.org(), staff, shop.location());
        return staff;
    }

    private UUID anotherLocation(Shop shop) {
        UUID location = jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Second', 'Street 2', 'ACTIVE')
                returning id
                """, UUID.class, shop.org());
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, shop.org(), shop.staff(), location);
        return location;
    }

    private UUID directLot(Shop shop, UUID account, long original, long remaining, OffsetDateTime expiresAt) {
        UUID origin = adjust(shop);
        return jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')
                returning id
                """, UUID.class, shop.org(), account, shop.membership(), origin, original, remaining, expiresAt);
    }

    private void creditWithoutLot(Shop shop, UUID account, long delta, long sequence) {
        UUID origin = adjust(shop);
        jdbc.update("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, account_sequence)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, shop.org(), shop.membership(), origin, account,
                delta < 0 ? "POINTS_DEBT_CREATE" : "POINTS_DEBT_RELEASE",
                Math.abs(delta), delta, sequence);
    }

    private void assertExpireLedger(UUID operationId, UUID lotId, long delta, long sequence) {
        Map<String, Object> row = jdbc.queryForMap("""
                select entry_type, account_delta, lot_delta, points_lot_id, account_sequence
                from loyalty.ledger_entry
                where operation_id = ?
                """, operationId);
        assertThat(text(row, "entry_type")).isEqualTo("POINTS_EXPIRE");
        assertThat(number(row, "account_delta")).isEqualTo(delta);
        assertThat(number(row, "lot_delta")).isEqualTo(delta);
        assertThat(uuid(row, "points_lot_id")).isEqualTo(lotId);
        assertThat(number(row, "account_sequence")).isEqualTo(sequence);
    }

    private OffsetDateTime past(String interval) {
        return jdbc.queryForObject("select clock_timestamp() - interval '" + interval + "'", OffsetDateTime.class);
    }

    private OffsetDateTime dbNow() {
        return jdbc.queryForObject("select clock_timestamp()", OffsetDateTime.class);
    }

    private OffsetDateTime lotExpires(UUID lot) {
        return jdbc.queryForObject("select expires_at from loyalty.points_lot where id = ?", OffsetDateTime.class, lot);
    }

    private UUID onlyLot(Shop shop) {
        return jdbc.queryForObject(
                "select id from loyalty.points_lot where organization_id = ?", UUID.class, shop.org());
    }

    private static OffsetDateTime offset(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value instanceof OffsetDateTime time) {
            return time;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant().atOffset(java.time.ZoneOffset.UTC);
        }
        return OffsetDateTime.parse(value.toString());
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

    private record Shop(UUID org, UUID staff, UUID customer, UUID membership, UUID location) {
    }

    private record PointsFinancialState(
            List<Map<String, Object>> accounts,
            List<Map<String, Object>> lots,
            List<Map<String, Object>> ledger,
            List<Map<String, Object>> operations,
            List<Map<String, Object>> outbox) {
    }

    private record Seed(UUID accountId, UUID lotId, OffsetDateTime expiresAt, UUID liveLotId) {
        private Seed(UUID accountId, UUID lotId, OffsetDateTime expiresAt) {
            this(accountId, lotId, expiresAt, null);
        }
    }

    private record Historical(
            UUID first, OffsetDateTime older, UUID second, OffsetDateTime newer, UUID empty) {
    }
}
