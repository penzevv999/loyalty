package dev.loyalty.platform.loyalty.stamps;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.sql.DataSource;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxDraftRejectedException;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionResult;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.points.JdbcPointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.points.TransientConflictRetry;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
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
class Pr005StampsRewardsIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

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
    LoyaltyEligibilityReader eligibility;

    @Autowired
    SameModeProgramResolver programs;

    @Autowired
    StampPurchaseExecutor stamps;

    @Autowired
    RewardRedemptionExecutor redemptions;

    @Autowired
    PointsPurchaseExecutor points;

    @Autowired
    ObjectMapper json;

    @Autowired
    dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter outbox;

    @Test
    void stampsSuiteSeesPostgres17AndFlywayV1ToV4() {
        String version = jdbc.queryForObject("select version()", String.class);
        System.out.println("PR005C_PG_VERSION " + version);
        assertThat(version).contains("PostgreSQL 17");
        assertThat(jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
    }

    @Test
    void lcr33PaidCoffeesAreNotInferredFromGrossAndBoundsRejectBeforeWrite() {
        Shop shop = shopWith(10);
        StampPurchaseResult result = stamps.recordStampPurchase(buy(shop, "three", 1, 3));
        assertThat(result.stampsEarned()).isEqualTo(3);
        assertThat(result.balance()).isEqualTo(3);
        assertThat(result.issuedRewardIds()).isEmpty();
        assertThat(result.openCycleOrdinal()).isEqualTo(1L);
        assertThat(result.openCycleProgress()).isEqualTo(3L);
        assertThat(result.openCycleThreshold()).isEqualTo(10);
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(ledger).hasSize(1);
        assertThat(text(ledger.get(0), "entry_type")).isEqualTo("STAMP_EARN");
        assertThat(number(ledger.get(0), "account_delta")).isEqualTo(3);
        assertThat(number(ledger.get(0), "nominal_quantity")).isEqualTo(3);
        assertThat(ledger.get(0).get("stamp_cycle_id")).isNotNull();
        assertThat(ledger.get(0).get("points_lot_id")).isNull();
        assertThat(ledger.get(0).get("reward_id")).isNull();
        assertThat(number(operation(result.operationId()), "gross_kopeks")).isEqualTo(1);
        assertThat(number(operation(result.operationId()), "cash_kopeks")).isEqualTo(1);

        StampPurchaseResult again = stamps.recordStampPurchase(buy(shop, "again", 500_000, 3));
        assertThat(again.stampsEarned()).isEqualTo(3);
        assertThat(again.balance()).isEqualTo(6);
        assertThat(sum(ledger(shop), "account_delta")).isEqualTo(6);
        assertRejected(shop, () -> stamps.recordStampPurchase(buy(shop, "zero", 1_000, 0)),
                LoyaltyErrorCode.INVALID_COMMAND);
        assertRejected(shop, () -> stamps.recordStampPurchase(buy(shop, "too-many", 1_000, 101)),
                LoyaltyErrorCode.INVALID_COMMAND);
        assertRejected(shop, () -> stamps.recordStampPurchase(buy(shop, "free", 0, 1)),
                LoyaltyErrorCode.INVALID_COMMAND);
    }

    @Test
    void lcr34ThresholdIssuesOneRewardAndConsumesTheFullCycle() {
        Shop shop = shopWith(4);
        StampPurchaseResult result = stamps.recordStampPurchase(buy(shop, "exact", 9_000, 4));
        System.out.println("LCR34 " + dump(shop));
        assertThat(result.balance()).isZero();
        assertThat(result.accountVersion()).isEqualTo(3);
        assertThat(result.issuedRewardIds()).hasSize(1);
        assertThat(result.openCycleOrdinal()).isNull();
        assertThat(result.openCycleProgress()).isNull();
        assertThat(result.openCycleThreshold()).isNull();
        List<Map<String, Object>> cycles = cycles(shop);
        assertThat(cycles).hasSize(1);
        assertThat(text(cycles.get(0), "status")).isEqualTo("COMPLETED");
        assertThat(number(cycles.get(0), "progress")).isEqualTo(4);
        assertThat(number(cycles.get(0), "threshold")).isEqualTo(4);
        assertThat(number(cycles.get(0), "ordinal")).isEqualTo(1);
        List<Map<String, Object>> rewards = rewards(shop);
        assertThat(rewards).hasSize(1);
        assertThat(text(rewards.get(0), "status")).isEqualTo("AVAILABLE");
        assertThat(uuid(rewards.get(0), "issued_operation_id")).isEqualTo(result.operationId());
        assertThat(rewards.get(0).get("redeemed_operation_id")).isNull();
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(texts(ledger, "entry_type")).containsExactly(
                "STAMP_EARN", "STAMP_REWARD_CONSUME", "REWARD_ISSUE");
        assertThat(numbers(ledger, "account_sequence")).containsExactly(1L, 2L, 3L);
        assertThat(number(ledger.get(0), "account_delta")).isEqualTo(4);
        assertThat(number(ledger.get(1), "account_delta")).isEqualTo(-4);
        assertThat(number(ledger.get(1), "nominal_quantity")).isEqualTo(4);
        assertThat(number(ledger.get(2), "account_delta")).isZero();
        assertThat(number(ledger.get(2), "nominal_quantity")).isZero();
        assertThat(uuid(ledger.get(1), "reward_id")).isEqualTo(result.issuedRewardIds().get(0));
        assertThat(uuid(ledger.get(2), "reward_id")).isEqualTo(result.issuedRewardIds().get(0));
        assertThat(uuid(ledger.get(1), "stamp_cycle_id")).isEqualTo(uuid(cycles.get(0), "id"));
        assertThat(balance(shop)).isZero();
        assertThat(version(shop)).isEqualTo(3);
        assertThat(outboxCount(shop)).isEqualTo(1);
        assertOutbox(result.operationId(), "PURCHASE", 3, 0, 4);
    }

    @Test
    void lcr35SevenCoffeesAtThresholdThreeIssueTwoRewardsAndLeaveOneOpen() {
        Shop shop = shopWith(3);
        StampPurchaseResult result = stamps.recordStampPurchase(buy(shop, "seven", 12_000, 7));
        System.out.println("LCR35 " + dump(shop));
        assertThat(result.stampsEarned()).isEqualTo(7);
        assertThat(result.balance()).isEqualTo(1);
        assertThat(result.accountVersion()).isEqualTo(7);
        assertThat(result.issuedRewardIds()).hasSize(2);
        assertThat(result.openCycleOrdinal()).isEqualTo(3L);
        assertThat(result.openCycleProgress()).isEqualTo(1L);
        assertThat(result.openCycleThreshold()).isEqualTo(3);
        List<Map<String, Object>> cycles = cycles(shop);
        assertThat(texts(cycles, "status")).containsExactly("COMPLETED", "COMPLETED", "OPEN");
        assertThat(numbers(cycles, "ordinal")).containsExactly(1L, 2L, 3L);
        assertThat(numbers(cycles, "progress")).containsExactly(3L, 3L, 1L);
        assertThat(rewards(shop)).hasSize(2);
        assertThat(texts(rewards(shop), "status")).containsExactly("AVAILABLE", "AVAILABLE");
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(texts(ledger, "entry_type")).containsExactly(
                "STAMP_EARN", "STAMP_REWARD_CONSUME", "REWARD_ISSUE",
                "STAMP_EARN", "STAMP_REWARD_CONSUME", "REWARD_ISSUE",
                "STAMP_EARN");
        assertThat(numbers(ledger, "account_sequence")).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        assertThat(sumOf(ledger, "STAMP_EARN")).isEqualTo(7);
        assertThat(sumOf(ledger, "STAMP_REWARD_CONSUME")).isEqualTo(-6);
        assertThat(balance(shop)).isEqualTo(1);
        assertThat(version(shop)).isEqualTo(7);
        assertThat(outboxCount(shop)).isEqualTo(1);
        assertCycleLinks(shop);
    }

    @Test
    void lcr36HistoricalCycleKeepsThresholdFiveAndNextCycleUsesSeven() {
        Shop shop = shopWith(5);
        UUID originalVersion = programId(shop, 1);
        Seed seed = seedOpenCycle(shop, originalVersion, 5, 4);
        UUID latest = program(shop, 2, 7);
        StampPurchaseResult result = stamps.recordStampPurchase(buy(shop, "cross", 8_000, 3));
        System.out.println("LCR36 " + dump(shop));
        assertThat(result.programVersionId()).isEqualTo(latest);
        assertThat(result.balance()).isEqualTo(2);
        assertThat(result.issuedRewardIds()).hasSize(1);
        assertThat(result.openCycleOrdinal()).isEqualTo(2L);
        assertThat(result.openCycleProgress()).isEqualTo(2L);
        assertThat(result.openCycleThreshold()).isEqualTo(7);
        Map<String, Object> oldCycle = cycle(seed.cycleId());
        assertThat(text(oldCycle, "status")).isEqualTo("COMPLETED");
        assertThat(number(oldCycle, "progress")).isEqualTo(5);
        assertThat(number(oldCycle, "threshold")).isEqualTo(5);
        assertThat(uuid(oldCycle, "program_version_id")).isEqualTo(originalVersion);
        Map<String, Object> open = cycles(shop).get(1);
        assertThat(text(open, "status")).isEqualTo("OPEN");
        assertThat(number(open, "ordinal")).isEqualTo(2);
        assertThat(uuid(open, "program_version_id")).isEqualTo(latest);
        assertThat(number(open, "threshold")).isEqualTo(7);
        assertThat(number(open, "progress")).isEqualTo(2);
        assertThat(balance(shop)).isEqualTo(2);
        assertThat(version(shop)).isEqualTo(5);
        assertThat(rewards(shop)).hasSize(1);
        assertThat(text(rewards(shop).get(0), "status")).isEqualTo("AVAILABLE");
        assertThat(uuid(rewards(shop).get(0), "issued_operation_id")).isEqualTo(result.operationId());
        assertThat(uuid(rewards(shop).get(0), "stamp_cycle_id")).isEqualTo(seed.cycleId());
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(ledger).hasSize(5);
        assertThat(uuid(ledger.get(0), "operation_id")).isEqualTo(seed.operationId());
        assertThat(text(ledger.get(0), "entry_type")).isEqualTo("STAMP_EARN");
        assertThat(number(ledger.get(0), "account_sequence")).isEqualTo(1);
        assertThat(number(ledger.get(0), "account_delta")).isEqualTo(4);
        assertThat(number(ledger.get(0), "nominal_quantity")).isEqualTo(4);
        assertThat(uuid(ledger.get(0), "stamp_cycle_id")).isEqualTo(seed.cycleId());
        assertThat(ledger.get(0).get("reward_id")).isNull();
        List<Map<String, Object>> fresh = ledger.subList(1, 5);
        assertThat(fresh).allSatisfy(row ->
                assertThat(uuid(row, "operation_id")).isEqualTo(result.operationId()));
        assertThat(texts(fresh, "entry_type")).containsExactly(
                "STAMP_EARN", "STAMP_REWARD_CONSUME", "REWARD_ISSUE", "STAMP_EARN");
        assertThat(numbers(fresh, "account_sequence")).containsExactly(2L, 3L, 4L, 5L);
        assertThat(numbers(fresh, "account_delta")).containsExactly(1L, -5L, 0L, 2L);
        assertThat(numbers(fresh, "nominal_quantity")).containsExactly(1L, 5L, 0L, 2L);
        UUID rewardId = result.issuedRewardIds().get(0);
        UUID newCycle = uuid(open, "id");
        assertThat(uuid(fresh.get(0), "stamp_cycle_id")).isEqualTo(seed.cycleId());
        assertThat(uuid(fresh.get(1), "stamp_cycle_id")).isEqualTo(seed.cycleId());
        assertThat(uuid(fresh.get(2), "stamp_cycle_id")).isEqualTo(seed.cycleId());
        assertThat(uuid(fresh.get(3), "stamp_cycle_id")).isEqualTo(newCycle);
        assertThat(fresh.get(0).get("reward_id")).isNull();
        assertThat(uuid(fresh.get(1), "reward_id")).isEqualTo(rewardId);
        assertThat(uuid(fresh.get(2), "reward_id")).isEqualTo(rewardId);
        assertThat(fresh.get(3).get("reward_id")).isNull();
        assertThat(number(fresh.get(1), "account_sequence"))
                .isGreaterThan(number(fresh.get(0), "account_sequence"));
        assertStampLedger(ledger.get(0), seed.operationId(), 1, "STAMP_EARN", 4, 4, seed.cycleId(), null);
        assertStampLedger(ledger.get(1), result.operationId(), 2, "STAMP_EARN", 1, 1, seed.cycleId(), null);
        assertStampLedger(ledger.get(2), result.operationId(), 3, "STAMP_REWARD_CONSUME", -5, 5, seed.cycleId(), rewardId);
        assertStampLedger(ledger.get(3), result.operationId(), 4, "REWARD_ISSUE", 0, 0, seed.cycleId(), rewardId);
        assertStampLedger(ledger.get(4), result.operationId(), 5, "STAMP_EARN", 2, 2, newCycle, null);
        assertThat(outboxCount(shop)).isEqualTo(1);
        assertOutbox(result.operationId(), "PURCHASE", 5, 2, 3);
    }

    @Test
    void lcr37ExactCompletionDoesNotCreateAnEmptyCycle() {
        Shop shop = shopWith(5);
        UUID firstVersion = programId(shop, 1);
        StampPurchaseResult exact = stamps.recordStampPurchase(buy(shop, "fill", 5_000, 5));
        assertThat(exact.openCycleOrdinal()).isNull();
        assertThat(exact.balance()).isZero();
        assertThat(cycles(shop)).hasSize(1);
        assertThat(text(cycles(shop).get(0), "status")).isEqualTo("COMPLETED");
        UUID latest = program(shop, 2, 9);
        StampPurchaseResult next = stamps.recordStampPurchase(buy(shop, "next", 5_000, 2));
        assertThat(next.openCycleOrdinal()).isEqualTo(2L);
        assertThat(next.openCycleProgress()).isEqualTo(2L);
        assertThat(next.openCycleThreshold()).isEqualTo(9);
        assertThat(next.programVersionId()).isEqualTo(latest);
        assertThat(next.issuedRewardIds()).isEmpty();
        List<Map<String, Object>> cycles = cycles(shop);
        assertThat(cycles).hasSize(2);
        assertThat(uuid(cycles.get(0), "program_version_id")).isEqualTo(firstVersion);
        assertThat(number(cycles.get(0), "progress")).isEqualTo(5);
        assertThat(text(cycles.get(1), "status")).isEqualTo("OPEN");
        assertThat(number(cycles.get(1), "ordinal")).isEqualTo(2);
        assertThat(count(shop, "OPEN")).isEqualTo(1);
    }

    @Test
    @Timeout(90)
    void lcr13AndLcr38ConcurrentPurchasesShareOneAccountWithoutDuplicateCycles() throws Exception {
        Shop first = shopWith(5);
        try (RowLock org = new RowLock(
                "select id from organizations.organization where id = ? for update", first.org())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<StampPurchaseResult> left = pool.submit(() ->
                        stamps.recordStampPurchase(buy(first, "race-a", 2_000, 2)));
                Future<StampPurchaseResult> right = pool.submit(() ->
                        stamps.recordStampPurchase(buy(first, "race-b", 2_000, 2)));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(org.pid()).isEmpty(), this::barrierEvidence);
                System.out.println("LCR13_BARRIER " + barrierEvidence());
                assertThat(accounts(first)).isZero();
                org.release();
                StampPurchaseResult a = left.get(30, TimeUnit.SECONDS);
                StampPurchaseResult b = right.get(30, TimeUnit.SECONDS);
                assertThat(accounts(first)).isEqualTo(1);
                assertThat(a.accountId()).isEqualTo(b.accountId());
                assertThat(List.of(a.operationId(), b.operationId())).doesNotHaveDuplicates();
                assertThat(balance(first)).isEqualTo(4);
                assertThat(version(first)).isEqualTo(2);
                assertThat(cycles(first)).hasSize(1);
                assertThat(number(cycles(first).get(0), "progress")).isEqualTo(4);
                assertThat(rewards(first)).isEmpty();
                assertThat(numbers(ledger(first), "account_sequence")).containsExactly(1L, 2L);
                assertThat(sumOf(ledger(first), "STAMP_EARN")).isEqualTo(4);
                assertThat(outboxCount(first)).isEqualTo(2);
            } finally {
                org.release();
                pool.shutdownNow();
            }
        }

        Shop shop = shopWith(3);
        UUID account = openAccount(shop);
        try (RowLock lock = new RowLock(
                "select id from loyalty.account where id = ? for update", account)) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<StampPurchaseResult> left = pool.submit(() ->
                        stamps.recordStampPurchase(buy(shop, "wide-a", 4_000, 4)));
                Future<StampPurchaseResult> right = pool.submit(() ->
                        stamps.recordStampPurchase(buy(shop, "wide-b", 4_000, 4)));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                System.out.println("LCR38_BARRIER " + barrierEvidence());
                assertThat(cycles(shop)).isEmpty();
                assertThat(operations(shop)).isZero();
                lock.release();
                StampPurchaseResult a = left.get(30, TimeUnit.SECONDS);
                StampPurchaseResult b = right.get(30, TimeUnit.SECONDS);
                System.out.println("LCR38 " + dump(shop));
                assertThat(List.of(a.operationId(), b.operationId())).doesNotHaveDuplicates();
                assertThat(a.accountId()).isEqualTo(account);
                assertThat(balance(shop)).isEqualTo(2);
                assertThat(version(shop)).isEqualTo(8);
                assertThat(numbers(cycles(shop), "ordinal")).containsExactly(1L, 2L, 3L);
                assertThat(texts(cycles(shop), "status")).containsExactly("COMPLETED", "COMPLETED", "OPEN");
                assertThat(count(shop, "OPEN")).isEqualTo(1);
                assertThat(rewards(shop)).hasSize(2);
                assertThat(sumOf(ledger(shop), "STAMP_EARN")).isEqualTo(8);
                assertThat(numbers(ledger(shop), "account_sequence"))
                        .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
                assertThat(outboxCount(shop)).isEqualTo(2);
                assertCycleLinks(shop);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void lcr39HistoricalCyclesStayImmutableAndInvalidStatesFailClosed() {
        Shop preserved = shopWith(4);
        StampPurchaseResult completed = stamps.recordStampPurchase(buy(preserved, "done", 4_000, 4));
        UUID cycleId = uuid(cycles(preserved).get(0), "id");
        program(preserved, 2, 8);
        stamps.recordStampPurchase(buy(preserved, "later", 4_000, 1));
        Map<String, Object> historical = cycle(cycleId);
        assertThat(text(historical, "status")).isEqualTo("COMPLETED");
        assertThat(number(historical, "threshold")).isEqualTo(4);
        assertThat(number(historical, "progress")).isEqualTo(4);
        assertThat(completed.issuedRewardIds()).hasSize(1);

        Shop reopened = shopWith(5);
        seedCycle(reopened, programId(reopened, 1), 5, 1, "REOPENED");
        assertRejected(reopened, () -> stamps.recordStampPurchase(buy(reopened, "nope", 1_000, 1)),
                LoyaltyErrorCode.HISTORICAL_CYCLE_REOPEN_UNSUPPORTED);
        assertThat(texts(cycles(reopened), "status")).containsExactly("REOPENED");

        Shop many = shopWith(5);
        UUID account = openAccount(many);
        insertCycle(many, account, programId(many, 1), 1, 5, 0, "OPEN");
        insertCycle(many, account, programId(many, 1), 2, 5, 0, "OPEN");
        assertRejected(many, () -> stamps.recordStampPurchase(buy(many, "many", 1_000, 1)),
                LoyaltyErrorCode.MULTIPLE_ACTIVE_STAMP_CYCLES);
        assertThat(cycles(many)).hasSize(2);

        Shop debt = shopWith(5);
        UUID debtor = openAccount(debt);
        jdbc.update("update loyalty.account set balance = -1 where id = ?", debtor);
        assertRejected(debt, () -> stamps.recordStampPurchase(buy(debt, "debt", 1_000, 1)),
                LoyaltyErrorCode.ACCOUNT_DEBT_NOT_SUPPORTED);
        assertThat(balance(debt)).isEqualTo(-1);
        assertThat(ledger(debt)).isEmpty();

        Shop mismatch = shopWith(5);
        seedOpenCycle(mismatch, programId(mismatch, 1), 5, 2);
        jdbc.update("update loyalty.stamp_cycle set progress = 1 where organization_id = ?", mismatch.org());
        assertRejected(mismatch, () -> stamps.recordStampPurchase(buy(mismatch, "mismatch", 1_000, 1)),
                LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        assertThat(balance(mismatch)).isEqualTo(2);
    }

    @Test
    void openAndReopenedCyclesFailClosedWithoutMutation() {
        Shop mixed = shopWith(5);
        UUID account = openAccount(mixed);
        UUID version = programId(mixed, 1);
        insertCycle(mixed, account, version, 1, 5, 1, "OPEN");
        insertCycle(mixed, account, version, 2, 5, 5, "REOPENED");
        FinancialState before = financialState(mixed);
        assertRejected(mixed, () -> stamps.recordStampPurchase(buy(mixed, "mixed", 1_000, 1)),
                LoyaltyErrorCode.HISTORICAL_CYCLE_REOPEN_UNSUPPORTED);
        assertThat(financialState(mixed)).isEqualTo(before);
        assertThat(texts(cycles(mixed), "status")).containsExactly("OPEN", "REOPENED");
        assertThat(numbers(cycles(mixed), "progress")).containsExactly(1L, 5L);
        assertThat(numbers(cycles(mixed), "threshold")).containsExactly(5L, 5L);

        Shop both = shopWith(5);
        UUID second = openAccount(both);
        UUID secondVersion = programId(both, 1);
        insertCycle(both, second, secondVersion, 1, 5, 5, "REOPENED");
        insertCycle(both, second, secondVersion, 2, 5, 4, "REOPENED");
        FinancialState secondBefore = financialState(both);
        assertRejected(both, () -> stamps.recordStampPurchase(buy(both, "both", 1_000, 1)),
                LoyaltyErrorCode.HISTORICAL_CYCLE_REOPEN_UNSUPPORTED);
        assertThat(financialState(both)).isEqualTo(secondBefore);
        assertThat(texts(cycles(both), "status")).containsExactly("REOPENED", "REOPENED");
    }

    @Test
    void lcr40RedemptionAcceptsOneAndFiftyAndRejectsZeroAndFiftyOne() {
        Shop one = shopWith(1);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(one, "one", 1_000, 1));
        long balanceBefore = balance(one);
        long versionBefore = version(one);
        RewardRedemptionResult redeemed = redemptions.redeemRewards(
                redeem(one, "use-one", issued.issuedRewardIds()));
        System.out.println("LCR40_ONE " + dump(one));
        assertThat(redeemed.redeemedRewardIds()).containsExactlyElementsOf(issued.issuedRewardIds());
        assertThat(redeemed.balance()).isEqualTo(balanceBefore).isZero();
        assertThat(redeemed.accountVersion()).isEqualTo(versionBefore + 1);
        assertThat(balance(one)).isEqualTo(balanceBefore);
        assertThat(version(one)).isEqualTo(versionBefore + 1);
        assertThat(text(rewards(one).get(0), "status")).isEqualTo("REDEEMED");
        assertThat(uuid(rewards(one).get(0), "redeemed_operation_id")).isEqualTo(redeemed.operationId());
        assertThat(countEntries(one, "REWARD_REDEEM")).isEqualTo(1);
        assertRedeemLinks(one, redeemed.operationId(), issued.issuedRewardIds(), versionBefore);
        assertOutbox(redeemed.operationId(), "REWARD_ONLY", version(one), balance(one), 0);
        assertThat(countKind(one, "REWARD_ONLY")).isEqualTo(1);

        assertRejected(one, () -> redemptions.redeemRewards(redeem(one, "none", List.of())),
                LoyaltyErrorCode.INVALID_COMMAND);
        List<UUID> tooMany = new ArrayList<>();
        for (int index = 0; index < 51; index++) {
            tooMany.add(UUID.randomUUID());
        }
        assertRejected(one, () -> redemptions.redeemRewards(redeem(one, "too-many", tooMany)),
                LoyaltyErrorCode.INVALID_COMMAND);

        Shop many = shopWith(1);
        stamps.recordStampPurchase(buy(many, "fifty", 50_000, 50));
        List<UUID> ids = jdbc.queryForList(
                "select id from loyalty.reward where organization_id = ? order by id", UUID.class, many.org());
        assertThat(ids).hasSize(50);
        long beforeBalance = balance(many);
        long beforeVersion = version(many);
        int operationsBefore = operations(many);
        RewardRedemptionResult all = redemptions.redeemRewards(redeem(many, "use-fifty", ids));
        System.out.println("LCR40_50 balance=" + balance(many) + " version=" + version(many)
                + " rewards=" + rewards(many).size() + " redeemLedger=" + countEntries(many, "REWARD_REDEEM")
                + " outbox=" + outboxCount(many));
        List<UUID> sorted = new ArrayList<>(ids);
        sorted.sort(Comparator.naturalOrder());
        assertThat(all.redeemedRewardIds()).containsExactlyElementsOf(sorted);
        assertThat(balance(many)).isEqualTo(beforeBalance).isZero();
        assertThat(version(many)).isEqualTo(beforeVersion + 50);
        assertThat(countEntries(many, "REWARD_REDEEM")).isEqualTo(50);
        assertThat(texts(rewards(many), "status")).allMatch("REDEEMED"::equals);
        assertThat(outboxCount(many)).isEqualTo(2);
        assertThat(numbers(ledger(many), "account_sequence")).hasSize(200);
        assertRedeemLinks(many, all.operationId(), sorted, beforeVersion);
        assertThat(countKind(many, "REWARD_ONLY")).isEqualTo(1);
        assertThat(operations(many)).isEqualTo(operationsBefore + 1);
        Map<String, Object> batch = operation(all.operationId());
        assertThat(text(batch, "kind")).isEqualTo("REWARD_ONLY");
        assertThat(text(batch, "status")).isEqualTo("COMPLETED");
        assertThat(batch.get("gross_kopeks")).isNull();
        assertThat(batch.get("cash_kopeks")).isNull();
        assertThat(batch.get("program_version_id")).isNull();
        assertThat(ledger(many).stream()
                .filter(row -> "REWARD_REDEEM".equals(text(row, "entry_type")))
                .map(row -> uuid(row, "operation_id"))
                .distinct())
                .containsExactly(all.operationId());
        System.out.println("LCR40_50_OPERATION id=" + all.operationId()
                + " kind=" + text(batch, "kind")
                + " status=" + text(batch, "status")
                + " gross=" + batch.get("gross_kopeks")
                + " cash=" + batch.get("cash_kopeks")
                + " programVersion=" + batch.get("program_version_id")
                + " redeemRows=" + countEntries(many, "REWARD_REDEEM")
                + " sequences=" + (beforeVersion + 1) + ".." + version(many));
        assertOutbox(all.operationId(), "REWARD_ONLY", version(many), balance(many), 0);
    }

    @Test
    @Timeout(60)
    void lcr41ConcurrentRedemptionOfOneRewardCommitsOnce() throws Exception {
        Shop shop = shopWith(1);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "prize", 1_000, 1));
        UUID rewardId = issued.issuedRewardIds().get(0);
        try (RowLock lock = new RowLock(
                "select id from loyalty.account where id = ? for update", issued.accountId())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<RewardRedemptionResult> left = pool.submit(() ->
                        redemptions.redeemRewards(redeem(shop, "red-a", List.of(rewardId))));
                Future<RewardRedemptionResult> right = pool.submit(() ->
                        redemptions.redeemRewards(redeem(shop, "red-b", List.of(rewardId))));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                System.out.println("LCR41_BARRIER " + barrierEvidence());
                assertThat(text(rewards(shop).get(0), "status")).isEqualTo("AVAILABLE");
                assertThat(countKind(shop, "REWARD_ONLY")).isZero();
                lock.release();
                Object first = finish(left);
                Object second = finish(right);
                System.out.println("LCR41 " + dump(shop) + " outcomes=" + outcomeName(first) + "," + outcomeName(second));
                List<Object> outcomes = List.of(first, second);
                assertThat(outcomes.stream().filter(RewardRedemptionResult.class::isInstance).count()).isEqualTo(1);
                assertThat(outcomes.stream().filter(item -> item instanceof LoyaltyFailure failure
                        && failure.code() == LoyaltyErrorCode.REWARD_NOT_AVAILABLE).count()).isEqualTo(1);
                assertThat(text(rewards(shop).get(0), "status")).isEqualTo("REDEEMED");
                assertThat(countEntries(shop, "REWARD_REDEEM")).isEqualTo(1);
                assertThat(countKind(shop, "REWARD_ONLY")).isEqualTo(1);
                assertThat(balance(shop)).isZero();
                assertThat(version(shop)).isEqualTo(issued.accountVersion() + 1);
                assertThat(outboxCount(shop)).isEqualTo(2);
                assertThat(count(shop, "OPEN")).isZero();
                assertThat(number(cycles(shop).get(0), "progress")).isEqualTo(1);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void lcr42ReplayReturnsPersistedSnapshotAndIgnoresRewardOrder() {
        Shop shop = shopWith(3);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "two", 7_000, 7));
        assertThat(issued.issuedRewardIds()).hasSize(2);
        List<UUID> forward = issued.issuedRewardIds();
        List<UUID> reversed = List.of(forward.get(1), forward.get(0));
        RewardRedemptionCommand command = redeem(shop, "same", forward);
        RewardRedemptionResult original = redemptions.redeemRewards(command);
        stamps.recordStampPurchase(buy(shop, "after", 1_000, 1));
        int operationsBefore = operations(shop);
        int ledgerBefore = ledger(shop).size();
        int rewardsBefore = rewards(shop).size();
        int outboxBefore = outboxCount(shop);
        RewardRedemptionResult replay = redemptions.redeemRewards(command);
        RewardRedemptionResult reordered = redemptions.redeemRewards(redeem(shop, "same", reversed));
        JsonNode stored = json.readTree(text(operation(original.operationId()), "snapshot"));
        System.out.println("LCR42 snapshotBalance=" + stored.get("balance").longValue()
                + " liveBalance=" + balance(shop) + " operation=" + original.operationId());
        assertThat(original.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.responseSnapshot()).isEqualTo(stored);
        assertThat(reordered.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.operationId()).isEqualTo(original.operationId());
        assertThat(reordered.operationId()).isEqualTo(original.operationId());
        assertThat(replay.balance()).isEqualTo(original.balance()).isEqualTo(1);
        assertThat(replay.accountVersion()).isEqualTo(original.accountVersion());
        assertThat(balance(shop)).isEqualTo(2);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
        assertThat(ledger(shop)).hasSize(ledgerBefore);
        assertThat(rewards(shop)).hasSize(rewardsBefore);
        assertThat(outboxCount(shop)).isEqualTo(outboxBefore);
        assertThat(countEntries(shop, "REWARD_REDEEM")).isEqualTo(2);
        assertThat(CanonicalRequestHasher.hash(command)).isEqualTo(CanonicalRequestHasher.hash(redeem(shop, "same", reversed)));
    }

    @Test
    void lcr43RewardOnlyIsNotAPurchaseAndAwardsNothing() {
        Shop shop = shopWith(4);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "card", 7_000, 4));
        long progress = number(cycles(shop).get(0), "progress");
        RewardRedemptionResult redeemed = redemptions.redeemRewards(
                redeem(shop, "free", issued.issuedRewardIds()));
        Map<String, Object> row = operation(redeemed.operationId());
        assertThat(text(row, "kind")).isEqualTo("REWARD_ONLY");
        assertThat(text(row, "status")).isEqualTo("COMPLETED");
        assertThat(row.get("gross_kopeks")).isNull();
        assertThat(row.get("cash_kopeks")).isNull();
        assertThat(row.get("program_version_id")).isNull();
        assertThat(countEntries(shop, "STAMP_EARN")).isEqualTo(1);
        assertThat(ledger(shop).stream().filter(entry -> redeemed.operationId().equals(uuid(entry, "operation_id")))
                .map(entry -> text(entry, "entry_type")).toList()).containsExactly("REWARD_REDEEM");
        assertThat(rewards(shop)).hasSize(1);
        assertThat(number(cycles(shop).get(0), "progress")).isEqualTo(progress);
        assertThat(text(cycles(shop).get(0), "status")).isEqualTo("COMPLETED");
        assertThat(balance(shop)).isZero();
        assertThat(pointsAccounts(shop)).isZero();
        assertThat(countEntries(shop, "POINTS_EARN")).isZero();
        assertThat(outboxCount(shop)).isEqualTo(2);
    }

    @Test
    void lcr44InvalidRedemptionsRollBackEveryReward() {
        Shop shop = shopWith(1);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "mine", 1_000, 2));
        UUID first = issued.issuedRewardIds().get(0);
        UUID second = issued.issuedRewardIds().get(1);
        Shop other = shopWith(1);
        UUID foreign = stamps.recordStampPurchase(buy(other, "foreign", 1_000, 1)).issuedRewardIds().get(0);
        UUID stranger = anotherMembership(shop);
        UUID foreignAccountReward = stamps.recordStampPurchase(new StampPurchaseCommand(
                shop.org(), shop.location(), stranger, shop.staff(), "stranger", 1_000, 1)).issuedRewardIds().get(0);

        assertRejected(shop, () -> redemptions.redeemRewards(redeem(shop, "cross", List.of(foreign))),
                LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        assertThat(text(reward(foreign), "status")).isEqualTo("AVAILABLE");
        assertRejected(shop, () -> redemptions.redeemRewards(redeem(shop, "wrong-account", List.of(foreignAccountReward))),
                LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        assertThat(text(reward(foreignAccountReward), "status")).isEqualTo("AVAILABLE");
        assertRejected(shop, () -> redemptions.redeemRewards(redeem(shop, "dup", List.of(first, first))),
                LoyaltyErrorCode.INVALID_COMMAND);
        redemptions.redeemRewards(redeem(shop, "first", List.of(first)));
        assertRejected(shop, () -> redemptions.redeemRewards(redeem(shop, "again", List.of(first))),
                LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        assertThat(countEntries(shop, "REWARD_REDEEM")).isEqualTo(1);
        assertRejected(shop, () -> redemptions.redeemRewards(
                redeem(shop, "mixed", List.of(second, UUID.randomUUID()))),
                LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        assertThat(text(reward(second), "status")).isEqualTo("AVAILABLE");
        assertThat(text(reward(first), "status")).isEqualTo("REDEEMED");
        assertThat(countKind(shop, "REWARD_ONLY")).isEqualTo(1);
    }

    @Test
    void lcr07MissingPointsAndSwitchedProgramsRejectBeforeMutation() {
        Shop missing = approvedShop();
        assertRejected(missing, () -> stamps.recordStampPurchase(buy(missing, "none", 1_000, 1)),
                LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED);
        Shop pointsShop = approvedShop();
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 1, 'POINTS', cast(? as jsonb))
                """, pointsShop.org(),
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}");
        assertRejected(pointsShop, () -> stamps.recordStampPurchase(buy(pointsShop, "points", 1_000, 1)),
                LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        Shop switched = shopWith(5);
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 2, 'POINTS', cast(? as jsonb))
                """, switched.org(),
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}");
        assertRejected(switched, () -> stamps.recordStampPurchase(buy(switched, "switch", 1_000, 1)),
                LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
    }

    @Test
    void lcr08To12TenantAndEligibilityFailuresDoNotWrite() {
        Shop left = shopWith(5);
        Shop right = approvedShop();
        program(right, 1, 5);
        assertThat(left.org()).isNotEqualTo(right.org());
        assertRejected(left, () -> stamps.recordStampPurchase(new StampPurchaseCommand(
                left.org(), left.location(), right.membership(), left.staff(), "other-member", 1_000, 1)),
                LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE);
        assertRejected(left, () -> stamps.recordStampPurchase(new StampPurchaseCommand(
                left.org(), right.location(), left.membership(), left.staff(), "other-location", 1_000, 1)),
                LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        assertThat(operations(right)).isZero();

        deny(shop -> jdbc.update("""
                update organizations.organization
                set approval_status = 'SUSPENDED', updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.org()), LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        deny(shop -> jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.location()), LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        deny(shop -> jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'CUSTOMER_REQUEST',
                    version = version + 1
                where id = ?
                """, shop.membership()), LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE);
        deny(shop -> jdbc.update("""
                update customers.customer
                set status = 'ANONYMIZED', phone_lookup_hmac = null, phone_ciphertext = null,
                    phone_crypto_key_version = null, phone_verified_at = null, display_name = null,
                    updated_at = clock_timestamp()
                where id = ?
                """, shop.customer()), LoyaltyErrorCode.CUSTOMER_NOT_ACTIVE);
        deny(shop -> jdbc.update(
                "update identity.staff_user set status = 'DISABLED', updated_at = clock_timestamp() where id = ?",
                shop.staff()), LoyaltyErrorCode.STAFF_NOT_ACTIVE);
        deny(shop -> jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.org(), shop.staff()), LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
        deny(shop -> jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, shop.org(), shop.staff(), shop.location()), LoyaltyErrorCode.LOCATION_ASSIGNMENT_REQUIRED);
    }

    @Test
    void lcr14OutboxFailureRollsBackCyclesRewardsAndLedger() {
        Shop shop = shopWith(3);
        StampPurchaseExecutor failing = new JdbcStampPurchaseExecutor(
                transactions, jdbcClient, eligibility, programs,
                draft -> {
                    throw new OutboxDraftRejectedException("FORCED");
                },
                json);
        assertThatThrownBy(() -> failing.recordStampPurchase(buy(shop, "rollback", 3_000, 7)))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThat(operations(shop)).isZero();
        assertThat(accounts(shop)).isZero();
        assertThat(cycles(shop)).isEmpty();
        assertThat(rewards(shop)).isEmpty();
        assertThat(ledger(shop)).isEmpty();
        assertThat(outboxCount(shop)).isZero();
    }

    @Test
    void lcr15ReplayKeepsTheOriginalSnapshotAfterLaterPurchaseAndBadRules() {
        Shop shop = shopWith(10);
        StampPurchaseCommand first = buy(shop, "replay", 2_000, 2);
        StampPurchaseResult original = stamps.recordStampPurchase(first);
        stamps.recordStampPurchase(buy(shop, "later", 2_000, 2));
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 2, 'STAMPS', cast(? as jsonb))
                """, shop.org(), "{\"earn\":1}");
        int operationsBefore = operations(shop);
        StampPurchaseResult replay = stamps.recordStampPurchase(first);
        JsonNode stored = json.readTree(text(operation(original.operationId()), "snapshot"));
        assertThat(replay.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.balance()).isEqualTo(2);
        assertThat(replay.accountVersion()).isEqualTo(1);
        assertThat(balance(shop)).isEqualTo(4);
        assertThat(version(shop)).isEqualTo(2);
        assertThatThrownBy(() -> stamps.recordStampPurchase(buy(shop, "bad", 2_000, 1)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_RULES);
        assertThat(operations(shop)).isEqualTo(operationsBefore);
        assertThat(stamps.recordStampPurchase(first).responseSnapshot()).isEqualTo(stored);
    }

    @Test
    void lcr16SameKeyWithADifferentRequestDoesNotLeakTheSnapshot() {
        Shop shop = shopWith(10);
        StampPurchaseResult original = stamps.recordStampPurchase(buy(shop, "once", 5_000, 3));
        UUID otherMember = anotherMembership(shop);
        assertReused(shop, new StampPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), "once", 4_000, 3), original);
        assertReused(shop, new StampPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), "once", 5_000, 4), original);
        assertReused(shop, new StampPurchaseCommand(
                shop.org(), shop.location(), otherMember, shop.staff(), "once", 5_000, 3), original);
        UUID otherStaff = anotherBarista(shop);
        UUID otherLocation = anotherLocation(shop);
        assertReused(shop, new StampPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), otherStaff, "once", 5_000, 3), original);
        assertReused(shop, new StampPurchaseCommand(
                shop.org(), otherLocation, shop.membership(), shop.staff(), "once", 5_000, 3), original);
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(accountsFor(otherMember)).isZero();
        assertThat(ledger(shop)).hasSize(1);
        assertThat(outboxCount(shop)).isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void lcr17ParallelSameKeyCommitsOnceThenReplays() throws Exception {
        Shop shop = shopWith(10);
        UUID account = openAccount(shop);
        StampPurchaseCommand command = buy(shop, "same-key", 3_000, 3);
        try (RowLock lock = new RowLock("select id from loyalty.account where id = ? for update", account)) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<StampPurchaseResult> first = pool.submit(() -> stamps.recordStampPurchase(command));
                waitUntil(() -> !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                Future<StampPurchaseResult> second = pool.submit(() -> stamps.recordStampPurchase(command));
                waitUntil(() -> blockers().size() >= 2, this::barrierEvidence);
                System.out.println("LCR17_BARRIER " + barrierEvidence());
                assertThat(operations(shop)).isZero();
                lock.release();
                StampPurchaseResult left = first.get(30, TimeUnit.SECONDS);
                StampPurchaseResult right = second.get(30, TimeUnit.SECONDS);
                assertThat(left.operationId()).isEqualTo(right.operationId());
                assertThat(left.responseSnapshot()).isEqualTo(right.responseSnapshot());
                assertThat(left.balance()).isEqualTo(3);
                assertThat(operations(shop)).isEqualTo(1);
                assertThat(ledger(shop)).hasSize(1);
                assertThat(cycles(shop)).hasSize(1);
                assertThat(outboxCount(shop)).isEqualTo(1);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void lcr18ScopesKeepTheSameKeyDistinct() {
        Shop shop = shopWith(1);
        StampPurchaseResult stamp = stamps.recordStampPurchase(buy(shop, "shared", 1_000, 1));
        assertThatThrownBy(() -> points.recordPointsPurchase(new PointsPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), "shared", 200_000, 0)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        assertThat(text(operation(stamp.operationId()), "idempotency_scope"))
                .isEqualTo(IdempotencyScopes.PURCHASE_STAMPS);
        assertThat(operations(shop)).isEqualTo(1);
        RewardRedemptionResult redeemed = redemptions.redeemRewards(
                redeem(shop, "shared", stamp.issuedRewardIds()));
        assertThat(text(operation(redeemed.operationId()), "idempotency_scope"))
                .isEqualTo(IdempotencyScopes.REWARD_ONLY);
        jdbc.update("""
                insert into loyalty.operation (
                    organization_id, membership_id, location_id, actor_user_id, kind, status,
                    gross_kopeks, idempotency_scope, idempotency_key, request_hash, committed_at
                ) values (?, ?, ?, ?, 'PURCHASE', 'COMPLETED', 100, ?, 'shared', ?, clock_timestamp())
                """, shop.org(), shop.membership(), shop.location(), shop.staff(),
                IdempotencyScopes.PURCHASE_POINTS, CanonicalRequestHasher.hash(new PointsPurchaseCommand(
                        shop.org(), shop.location(), shop.membership(), shop.staff(), "shared", 100, 0)));
        assertThat(jdbc.queryForList("""
                select idempotency_scope from loyalty.operation
                where organization_id = ? and idempotency_key = 'shared'
                order by idempotency_scope
                """, String.class, shop.org())).containsExactly(
                "PURCHASE_POINTS", "PURCHASE_STAMPS", "REWARD_ONLY");
    }

    @Test
    void lcr19And20LedgerProjectionFollowsTheTrigger() throws Exception {
        Shop shop = shopWith(3);
        stamps.recordStampPurchase(buy(shop, "books", 7_000, 7));
        List<Map<String, Object>> ledger = ledger(shop);
        assertThat(numbers(ledger, "account_sequence")).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        assertThat(balance(shop)).isEqualTo(sum(ledger, "account_delta")).isEqualTo(1);
        assertThat(version(shop)).isEqualTo(ledger.size());
        String purchase = Files.readString(Path.of(
                "src/main/java/dev/loyalty/platform/loyalty/stamps/JdbcStampPurchaseExecutor.java"));
        String redemption = Files.readString(Path.of(
                "src/main/java/dev/loyalty/platform/loyalty/stamps/JdbcRewardRedemptionExecutor.java"));
        assertThat(purchase.toLowerCase()).doesNotContain("update loyalty.account");
        assertThat(redemption.toLowerCase()).doesNotContain("update loyalty.account");
        assertThat(purchase.toLowerCase()).doesNotContain("insert into infrastructure.outbox");
        assertThat(redemption.toLowerCase()).doesNotContain("insert into infrastructure.outbox");
    }

    @Test
    void p001SameModeThresholdUpdateStillRedeems() {
        Shop shop = shopWith(5);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "card", 5_000, 5));
        Map<String, Object> cycleBefore = cycles(shop).get(0);
        long balanceBefore = balance(shop);
        long versionBefore = version(shop);
        program(shop, 2, 7);
        RewardRedemptionResult redeemed = redemptions.redeemRewards(
                redeem(shop, "later-threshold", issued.issuedRewardIds()));
        System.out.println("P001_SAME_MODE balance=" + balance(shop) + " version=" + version(shop)
                + " programVersion=" + operation(redeemed.operationId()).get("program_version_id")
                + " cycle=" + cycle(uuid(cycleBefore, "id")));
        assertThat(text(reward(issued.issuedRewardIds().get(0)), "status")).isEqualTo("REDEEMED");
        assertRedeemLinks(shop, redeemed.operationId(), issued.issuedRewardIds(), versionBefore);
        assertThat(balance(shop)).isEqualTo(balanceBefore).isZero();
        assertThat(version(shop)).isEqualTo(versionBefore + 1);
        assertThat(number(cycle(uuid(cycleBefore, "id")), "progress")).isEqualTo(number(cycleBefore, "progress"));
        assertThat(text(cycle(uuid(cycleBefore, "id")), "status")).isEqualTo("COMPLETED");
        assertThat(number(cycle(uuid(cycleBefore, "id")), "threshold")).isEqualTo(5);
        assertThat(operation(redeemed.operationId()).get("program_version_id")).isNull();
        assertThat(text(operation(redeemed.operationId()), "kind")).isEqualTo("REWARD_ONLY");
        assertThat(outboxCount(shop)).isEqualTo(2);
        assertOutbox(redeemed.operationId(), "REWARD_ONLY", version(shop), balance(shop), 0);
    }

    @Test
    void p001MixedHistoryRejectsNewRedemptionAndPreservesReplay() {
        Shop rejected = shopWith(5);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(rejected, "card", 5_000, 5));
        publishPoints(rejected, 2);
        FinancialState stampsToPoints = financialState(rejected);
        System.out.println("P001_STAMPS_POINTS before " + dump(rejected));
        assertRejected(rejected, () -> redemptions.redeemRewards(redeem(rejected, "blocked", issued.issuedRewardIds())),
                LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
        assertThat(financialState(rejected)).isEqualTo(stampsToPoints);
        System.out.println("RC001_STAMPS_POINTS " + stampsToPoints);
        assertThat(text(reward(issued.issuedRewardIds().get(0)), "status")).isEqualTo("AVAILABLE");
        assertThat(reward(issued.issuedRewardIds().get(0)).get("redeemed_operation_id")).isNull();
        assertThat(countKind(rejected, "REWARD_ONLY")).isZero();
        assertThat(pending(rejected)).isZero();
        assertThat(countEntries(rejected, "REWARD_REDEEM")).isZero();
        assertThat(outboxCount(rejected)).isEqualTo(1);
        System.out.println("P001_STAMPS_POINTS after " + dump(rejected));

        program(rejected, 3, 9);
        FinancialState stampsPointsStamps = financialState(rejected);
        System.out.println("P001_STAMPS_POINTS_STAMPS before " + dump(rejected));
        assertRejected(rejected, () -> redemptions.redeemRewards(redeem(rejected, "still-blocked", issued.issuedRewardIds())),
                LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
        assertThat(financialState(rejected)).isEqualTo(stampsPointsStamps);
        System.out.println("RC001_STAMPS_POINTS_STAMPS " + stampsPointsStamps);
        assertThat(text(reward(issued.issuedRewardIds().get(0)), "status")).isEqualTo("AVAILABLE");
        assertThat(pending(rejected)).isZero();
        assertThat(countKind(rejected, "REWARD_ONLY")).isZero();
        assertThat(countEntries(rejected, "REWARD_REDEEM")).isZero();
        assertThat(balance(rejected)).isZero();
        assertThat(version(rejected)).isEqualTo(issued.accountVersion());
        System.out.println("P001_STAMPS_POINTS_STAMPS after " + dump(rejected));

        Shop replayed = shopWith(5);
        StampPurchaseResult firstIssue = stamps.recordStampPurchase(buy(replayed, "card", 5_000, 5));
        RewardRedemptionCommand command = redeem(replayed, "kept", firstIssue.issuedRewardIds());
        RewardRedemptionResult original = redemptions.redeemRewards(command);
        JsonNode stored = json.readTree(text(operation(original.operationId()), "snapshot"));
        publishPoints(replayed, 2);
        int operationsBefore = operations(replayed);
        int ledgerBefore = ledger(replayed).size();
        int outboxBefore = outboxCount(replayed);
        RewardRedemptionResult replay = redemptions.redeemRewards(command);
        System.out.println("P001_REPLAY operation=" + replay.operationId()
                + " snapshotBalance=" + stored.get("balance").longValue()
                + " liveVersion=" + version(replayed));
        assertThat(replay.responseSnapshot()).isEqualTo(stored);
        assertThat(replay.operationId()).isEqualTo(original.operationId());
        assertThat(replay.balance()).isEqualTo(original.balance());
        assertThat(replay.accountVersion()).isEqualTo(original.accountVersion());
        assertThat(operations(replayed)).isEqualTo(operationsBefore);
        assertThat(ledger(replayed)).hasSize(ledgerBefore);
        assertThat(outboxCount(replayed)).isEqualTo(outboxBefore);
        assertThat(countEntries(replayed, "REWARD_REDEEM")).isEqualTo(1);

        jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'CUSTOMER_REQUEST',
                    version = version + 1
                where id = ?
                """, replayed.membership());
        assertThatThrownBy(() -> redemptions.redeemRewards(command))
                .isInstanceOf(LoyaltyFailure.class)
                .hasMessage(LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE.name())
                .satisfies(error -> assertThat(error.toString()).doesNotContain(original.operationId().toString()));
        assertThat(operations(replayed)).isEqualTo(operationsBefore);
        assertThat(ledger(replayed)).hasSize(ledgerBefore);
        assertThat(outboxCount(replayed)).isEqualTo(outboxBefore);
    }

    @Test
    void redemptionOutboxFailureRollsBackTheReward() {
        Shop shop = shopWith(4);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "card", 4_000, 4));
        UUID rewardId = issued.issuedRewardIds().get(0);
        Map<String, Object> cycleBefore = cycles(shop).get(0);
        long balanceBefore = balance(shop);
        long versionBefore = version(shop);
        int ledgerBefore = ledger(shop).size();
        int outboxBefore = outboxCount(shop);
        JdbcRewardRedemptionExecutor failing = new JdbcRewardRedemptionExecutor(
                transactions, jdbcClient, eligibility,
                draft -> {
                    throw new OutboxDraftRejectedException("FORCED");
                },
                json);
        assertThatThrownBy(() -> failing.redeemRewards(redeem(shop, "outbox", List.of(rewardId))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        System.out.println("REDEEM_OUTBOX_ROLLBACK " + dump(shop));
        assertThat(text(reward(rewardId), "status")).isEqualTo("AVAILABLE");
        assertThat(reward(rewardId).get("redeemed_operation_id")).isNull();
        assertThat(balance(shop)).isEqualTo(balanceBefore);
        assertThat(version(shop)).isEqualTo(versionBefore);
        assertThat(number(cycles(shop).get(0), "progress")).isEqualTo(number(cycleBefore, "progress"));
        assertThat(text(cycles(shop).get(0), "status")).isEqualTo(text(cycleBefore, "status"));
        assertThat(ledger(shop)).hasSize(ledgerBefore);
        assertThat(countEntries(shop, "REWARD_REDEEM")).isZero();
        assertThat(countKind(shop, "REWARD_ONLY")).isZero();
        assertThat(pending(shop)).isZero();
        assertThat(outboxCount(shop)).isEqualTo(outboxBefore);
    }

    @Test
    void lcr16RewardFingerprintConflictsDoNotChangeRewards() {
        Shop shop = shopWith(1);
        StampPurchaseResult issued = stamps.recordStampPurchase(buy(shop, "two", 2_000, 2));
        UUID first = issued.issuedRewardIds().get(0);
        UUID second = issued.issuedRewardIds().get(1);
        RewardRedemptionResult original = redemptions.redeemRewards(redeem(shop, "once", List.of(first)));
        UUID otherMember = anotherMembership(shop);
        UUID otherStaff = anotherBarista(shop);
        UUID otherLocation = anotherLocation(shop);
        assertRewardReused(shop, new RewardRedemptionCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), "once", List.of(second)), original);
        assertRewardReused(shop, new RewardRedemptionCommand(
                shop.org(), shop.location(), otherMember, shop.staff(), "once", List.of(first)), original);
        assertRewardReused(shop, new RewardRedemptionCommand(
                shop.org(), shop.location(), shop.membership(), otherStaff, "once", List.of(first)), original);
        assertRewardReused(shop, new RewardRedemptionCommand(
                shop.org(), otherLocation, shop.membership(), shop.staff(), "once", List.of(first)), original);
        assertThat(text(reward(first), "status")).isEqualTo("REDEEMED");
        assertThat(text(reward(second), "status")).isEqualTo("AVAILABLE");
        assertThat(countEntries(shop, "REWARD_REDEEM")).isEqualTo(1);
        assertThat(countKind(shop, "REWARD_ONLY")).isEqualTo(1);
        assertThat(outboxCount(shop)).isEqualTo(2);
        assertThat(accountsFor(otherMember)).isZero();
    }

    @Test
    @Timeout(60)
    void lcr17SameKeyPurchaseThatReachesThresholdIssuesOneReward() throws Exception {
        Shop shop = shopWith(4);
        UUID account = openAccount(shop);
        StampPurchaseCommand command = buy(shop, "fill-once", 4_000, 4);
        try (RowLock lock = new RowLock("select id from loyalty.account where id = ? for update", account)) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<StampPurchaseResult> first = pool.submit(() -> stamps.recordStampPurchase(command));
                waitUntil(() -> !blockedBy(lock.pid()).isEmpty(), this::barrierEvidence);
                Future<StampPurchaseResult> second = pool.submit(() -> stamps.recordStampPurchase(command));
                waitUntil(() -> blockers().size() >= 2, this::barrierEvidence);
                System.out.println("LCR17_REWARD_BARRIER " + barrierEvidence());
                assertThat(rewards(shop)).isEmpty();
                assertThat(operations(shop)).isZero();
                lock.release();
                StampPurchaseResult left = first.get(30, TimeUnit.SECONDS);
                StampPurchaseResult right = second.get(30, TimeUnit.SECONDS);
                System.out.println("LCR17_REWARD " + dump(shop));
                JsonNode stored = json.readTree(text(operation(left.operationId()), "snapshot"));
                assertThat(left.operationId()).isEqualTo(right.operationId());
                assertThat(left.responseSnapshot()).isEqualTo(stored);
                assertThat(right.responseSnapshot()).isEqualTo(stored);
                assertThat(balance(shop)).isZero();
                assertThat(version(shop)).isEqualTo(3);
                assertThat(cycles(shop)).hasSize(1);
                assertThat(text(cycles(shop).get(0), "status")).isEqualTo("COMPLETED");
                assertThat(number(cycles(shop).get(0), "ordinal")).isEqualTo(1);
                assertThat(rewards(shop)).hasSize(1);
                assertThat(countEntries(shop, "STAMP_EARN")).isEqualTo(1);
                assertThat(countEntries(shop, "STAMP_REWARD_CONSUME")).isEqualTo(1);
                assertThat(countEntries(shop, "REWARD_ISSUE")).isEqualTo(1);
                assertThat(numbers(ledger(shop), "account_sequence")).containsExactly(1L, 2L, 3L);
                assertThat(operations(shop)).isEqualTo(1);
                assertThat(text(operation(left.operationId()), "status")).isEqualTo("COMPLETED");
                assertThat(outboxCount(shop)).isEqualTo(1);
            } finally {
                lock.release();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void rewardIssuingPurchaseRetriesAfterControlledSerializationFault() {
        Shop shop = shopWith(4);
        CountingTransactionManager counted = new CountingTransactionManager(transactions);
        AtomicInteger raises = new AtomicInteger();
        AtomicInteger pauses = new AtomicInteger();
        AtomicBoolean backoffInsideTransaction = new AtomicBoolean(false);
        List<String> txids = new java.util.concurrent.CopyOnWriteArrayList<>();
        JdbcStampPurchaseExecutor executor = new JdbcStampPurchaseExecutor(
                counted, jdbcClient, eligibility, programs,
                draft -> {
                    txids.add(jdbc.queryForObject("select pg_current_xact_id()::text", String.class));
                    if (raises.incrementAndGet() == 1) {
                        jdbc.execute("""
                                DO $$ BEGIN
                                  RAISE EXCEPTION 'controlled serialization fault'
                                  USING ERRCODE = '40001';
                                END $$
                                """);
                    }
                    return outbox.append(draft);
                },
                json,
                new TransientConflictRetry(attempt -> {
                    pauses.incrementAndGet();
                    backoffInsideTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
                }, 3));
        StampPurchaseResult result = executor.recordStampPurchase(buy(shop, "retry-reward", 4_000, 4));
        System.out.println("RETRY_FAULT sqlstate=40001 controlled txids=" + txids
                + " raises=" + raises.get() + " pauses=" + pauses.get() + " begins=" + counted.begins);
        assertThat(result.issuedRewardIds()).hasSize(1);
        assertThat(result.balance()).isZero();
        assertThat(result.accountVersion()).isEqualTo(3);
        assertThat(counted.begins).isEqualTo(2);
        assertThat(raises.get()).isEqualTo(2);
        assertThat(pauses.get()).isEqualTo(1);
        assertThat(backoffInsideTransaction.get()).isFalse();
        assertThat(txids).hasSize(2).doesNotHaveDuplicates();
        assertThat(rewards(shop)).hasSize(1);
        assertThat(cycles(shop)).hasSize(1);
        assertThat(number(cycles(shop).get(0), "ordinal")).isEqualTo(1);
        assertThat(ledger(shop)).hasSize(3);
        assertThat(balance(shop)).isZero();
        assertThat(version(shop)).isEqualTo(3);
        assertThat(operations(shop)).isEqualTo(1);
        assertThat(text(operation(result.operationId()), "status")).isEqualTo("COMPLETED");
        assertThat(pending(shop)).isZero();
        assertThat(outboxCount(shop)).isEqualTo(1);
    }

    @Test
    void redemptionAmbientGuardRetriesSerializationAndDoesNotRetryStatementTimeout() {
        Shop ambientShop = shopWith(1);
        StampPurchaseResult ambientIssue = stamps.recordStampPurchase(buy(ambientShop, "card", 1_000, 1));
        CountingTransactionManager counted = new CountingTransactionManager(transactions);
        AtomicInteger pauses = new AtomicInteger();
        JdbcRewardRedemptionExecutor executor = new JdbcRewardRedemptionExecutor(
                counted, jdbcClient, eligibility, outbox, json,
                new TransientConflictRetry(attempt -> pauses.incrementAndGet(), 3));
        RewardRedemptionCommand command = redeem(ambientShop, "ambient", ambientIssue.issuedRewardIds());
        TransactionTemplate outer = new TransactionTemplate(transactions);
        outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            IllegalStateException error = org.assertj.core.api.Assertions.catchThrowableOfType(
                    IllegalStateException.class, () -> executor.redeemRewards(command));
            assertThat(error).isNotNull().hasMessageContaining("ambient transaction");
            assertThat(java.util.Arrays.stream(error.getStackTrace()).map(StackTraceElement::getClassName))
                    .noneMatch(name -> name.contains("TransientConflictRetry"));
            assertThat(counted.begins).isZero();
            assertThat(pauses.get()).isZero();
            assertThat(status.isRollbackOnly()).isFalse();
            assertThat(text(reward(ambientIssue.issuedRewardIds().get(0)), "status")).isEqualTo("AVAILABLE");
            assertThat(countKind(ambientShop, "REWARD_ONLY")).isZero();
        });

        Shop retryShop = shopWith(1);
        StampPurchaseResult retryIssue = stamps.recordStampPurchase(buy(retryShop, "card", 1_000, 1));
        long balanceBefore = balance(retryShop);
        long versionBefore = version(retryShop);
        CountingTransactionManager retryCounted = new CountingTransactionManager(transactions);
        AtomicInteger raises = new AtomicInteger();
        AtomicInteger retryPauses = new AtomicInteger();
        AtomicBoolean backoffInside = new AtomicBoolean(false);
        List<String> txids = new java.util.concurrent.CopyOnWriteArrayList<>();
        JdbcRewardRedemptionExecutor retried = new JdbcRewardRedemptionExecutor(
                retryCounted, jdbcClient, eligibility,
                draft -> {
                    txids.add(jdbc.queryForObject("select pg_current_xact_id()::text", String.class));
                    if (raises.incrementAndGet() == 1) {
                        jdbc.execute("""
                                DO $$ BEGIN
                                  RAISE EXCEPTION 'controlled serialization fault'
                                  USING ERRCODE = '40001';
                                END $$
                                """);
                    }
                    return outbox.append(draft);
                },
                json,
                new TransientConflictRetry(attempt -> {
                    retryPauses.incrementAndGet();
                    backoffInside.set(TransactionSynchronizationManager.isActualTransactionActive());
                }, 3));
        RewardRedemptionResult redeemed = retried.redeemRewards(
                redeem(retryShop, "retry", retryIssue.issuedRewardIds()));
        System.out.println("REDEEM_RETRY_40001 txids=" + txids + " pauses=" + retryPauses.get()
                + " begins=" + retryCounted.begins + " version=" + version(retryShop));
        assertThat(redeemed.balance()).isEqualTo(balanceBefore);
        assertThat(redeemed.accountVersion()).isEqualTo(versionBefore + 1);
        assertThat(retryCounted.begins).isEqualTo(2);
        assertThat(raises.get()).isEqualTo(2);
        assertThat(retryPauses.get()).isEqualTo(1);
        assertThat(backoffInside.get()).isFalse();
        assertThat(txids).hasSize(2).doesNotHaveDuplicates();
        assertThat(countEntries(retryShop, "REWARD_REDEEM")).isEqualTo(1);
        assertThat(countKind(retryShop, "REWARD_ONLY")).isEqualTo(1);
        assertThat(outboxCount(retryShop)).isEqualTo(2);
        assertThat(text(reward(retryIssue.issuedRewardIds().get(0)), "status")).isEqualTo("REDEEMED");

        Shop timeoutShop = shopWith(1);
        StampPurchaseResult timeoutIssue = stamps.recordStampPurchase(buy(timeoutShop, "card", 1_000, 1));
        AtomicInteger timeoutRaises = new AtomicInteger();
        AtomicInteger timeoutPauses = new AtomicInteger();
        JdbcRewardRedemptionExecutor timingOut = new JdbcRewardRedemptionExecutor(
                transactions, jdbcClient, eligibility,
                draft -> {
                    timeoutRaises.incrementAndGet();
                    jdbc.execute("""
                            DO $$ BEGIN
                              RAISE EXCEPTION 'controlled statement timeout'
                              USING ERRCODE = '57014';
                            END $$
                            """);
                    return null;
                },
                json,
                new TransientConflictRetry(attempt -> timeoutPauses.incrementAndGet(), 3));
        assertThatThrownBy(() -> timingOut.redeemRewards(redeem(timeoutShop, "timeout", timeoutIssue.issuedRewardIds())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .satisfies(error -> assertThat(sqlState(error)).isEqualTo("57014"));
        System.out.println("REDEEM_57014 raises=" + timeoutRaises.get() + " pauses=" + timeoutPauses.get()
                + " status=" + text(reward(timeoutIssue.issuedRewardIds().get(0)), "status"));
        assertThat(timeoutRaises.get()).isEqualTo(1);
        assertThat(timeoutPauses.get()).isZero();
        assertThat(text(reward(timeoutIssue.issuedRewardIds().get(0)), "status")).isEqualTo("AVAILABLE");
        assertThat(countEntries(timeoutShop, "REWARD_REDEEM")).isZero();
        assertThat(countKind(timeoutShop, "REWARD_ONLY")).isZero();
        assertThat(pending(timeoutShop)).isZero();
        assertThat(outboxCount(timeoutShop)).isEqualTo(1);
    }

    @Test
    void transactionPolicyRejectsAmbientWorkRetriesDeadlockAndKeepsProductionTimeouts() {
        Shop shop = shopWith(5);
        CountingTransactionManager counted = new CountingTransactionManager(transactions);
        AtomicInteger pauses = new AtomicInteger();
        JdbcStampPurchaseExecutor executor = new JdbcStampPurchaseExecutor(
                counted, jdbcClient, eligibility, programs, outbox, json,
                new TransientConflictRetry(attempt -> pauses.incrementAndGet(), 3));
        StampPurchaseCommand command = buy(shop, "ambient", 1_000, 1);
        TransactionTemplate outer = new TransactionTemplate(transactions);
        outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            assertThatThrownBy(() -> executor.recordStampPurchase(command))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ambient transaction");
            assertThat(counted.begins).isZero();
            assertThat(pauses.get()).isZero();
            assertThat(status.isRollbackOnly()).isFalse();
            assertThat(operations(shop)).isZero();
        });
        StampPurchaseResult standalone = executor.recordStampPurchase(command);
        assertThat(counted.begins).isEqualTo(1);
        assertThat(standalone.stampsEarned()).isEqualTo(1);

        AtomicReference<String> timeouts = new AtomicReference<>();
        LoyaltyEligibilityReader observing = (organizationId, locationId, membershipId, staffUserId) -> {
            timeouts.set(jdbc.queryForObject(
                    "select current_setting('lock_timeout') || '/' || current_setting('statement_timeout')",
                    String.class));
            eligibility.assertEligible(organizationId, locationId, membershipId, staffUserId);
        };
        new JdbcStampPurchaseExecutor(transactions, jdbcClient, observing, programs, outbox, json)
                .recordStampPurchase(buy(shop, "timeouts", 1_000, 1));
        assertThat(timeouts.get()).isEqualTo("2s/10s");

        AtomicInteger attempts = new AtomicInteger();
        JdbcStampPurchaseExecutor retried = new JdbcStampPurchaseExecutor(
                transactions, jdbcClient, eligibility, programs,
                draft -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new RuntimeException(new SQLException("deadlock detected", "40P01"));
                    }
                    return outbox.append(draft);
                },
                json,
                new TransientConflictRetry(attempt -> pauses.incrementAndGet(), 3));
        StampPurchaseResult recovered = retried.recordStampPurchase(buy(shop, "deadlock", 1_000, 1));
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(recovered.stampsEarned()).isEqualTo(1);
        assertThat(countKind(shop, "PURCHASE")).isEqualTo(3);

        StampPurchaseResult prize = stamps.recordStampPurchase(buy(shop, "prize", 4_000, 4));
        JdbcRewardRedemptionExecutor failing = new JdbcRewardRedemptionExecutor(
                transactions, jdbcClient, eligibility,
                draft -> {
                    throw new RuntimeException(new SQLException("canceling statement due to lock timeout", "55P03"));
                },
                json,
                new TransientConflictRetry(attempt -> {
                    throw new IllegalStateException("reward timeout was retried");
                }, 3));
        assertThatThrownBy(() -> failing.redeemRewards(redeem(shop, "locked", prize.issuedRewardIds())))
                .isInstanceOf(RuntimeException.class)
                .hasRootCauseInstanceOf(SQLException.class);
        assertThat(text(reward(prize.issuedRewardIds().get(0)), "status")).isEqualTo("AVAILABLE");
        assertThat(countKind(shop, "REWARD_ONLY")).isZero();
    }

    private void assertOutbox(UUID operationId, String kind, long version, long balance, int stampsEarned) {
        Map<String, Object> event = jdbc.queryForMap("""
                select id, producer, aggregate_type, aggregate_id, event_type, schema_version,
                       payload::text as payload, correlation_id, published_at
                from infrastructure.outbox_event
                where aggregate_id = ?
                """, operationId);
        UUID eventId = UUID.nameUUIDFromBytes(
                ("loyalty:event:v1:" + operationId).getBytes(StandardCharsets.UTF_8));
        assertThat(uuid(event, "id")).isEqualTo(eventId);
        assertThat(text(event, "producer")).isEqualTo("loyalty");
        assertThat(text(event, "aggregate_type")).isEqualTo("loyalty.operation");
        assertThat(text(event, "event_type")).isEqualTo("loyalty.operation.completed");
        assertThat(number(event, "schema_version")).isEqualTo(1);
        assertThat(uuid(event, "aggregate_id")).isEqualTo(operationId);
        assertThat(uuid(event, "correlation_id")).isEqualTo(operationId);
        assertThat(event.get("published_at")).isNull();
        JsonNode payload = json.readTree(text(event, "payload"));
        assertThat(payload.get("kind").stringValue()).isEqualTo(kind);
        assertThat(payload.get("assetType").stringValue()).isEqualTo("STAMPS");
        assertThat(payload.get("accountVersion").longValue()).isEqualTo(version);
        assertThat(payload.get("balance").longValue()).isEqualTo(balance);
        assertThat(payload.get("stampsEarned").intValue()).isEqualTo(stampsEarned);
        assertThat(payload.toString().toLowerCase()).doesNotContain("phone", "otp", "password", "token");
    }

    private void assertCycleLinks(Shop shop) {
        for (Map<String, Object> cycle : cycles(shop)) {
            UUID cycleId = uuid(cycle, "id");
            List<Map<String, Object>> rows = ledger(shop).stream()
                    .filter(row -> cycleId.equals(uuid(row, "stamp_cycle_id")))
                    .toList();
            long earn = rows.stream()
                    .filter(row -> "STAMP_EARN".equals(text(row, "entry_type")))
                    .mapToLong(row -> number(row, "account_delta"))
                    .sum();
            assertThat(earn).isEqualTo(number(cycle, "progress"));
            if ("COMPLETED".equals(text(cycle, "status"))) {
                Map<String, Object> reward = rewards(shop).stream()
                        .filter(row -> cycleId.equals(uuid(row, "stamp_cycle_id")))
                        .findFirst()
                        .orElseThrow();
                List<Long> consume = rows.stream()
                        .filter(row -> "STAMP_REWARD_CONSUME".equals(text(row, "entry_type")))
                        .map(row -> number(row, "account_sequence"))
                        .toList();
                List<Long> issue = rows.stream()
                        .filter(row -> "REWARD_ISSUE".equals(text(row, "entry_type")))
                        .map(row -> number(row, "account_sequence"))
                        .toList();
                Map<String, Object> consumeRow = rows.stream()
                        .filter(row -> "STAMP_REWARD_CONSUME".equals(text(row, "entry_type")))
                        .findFirst()
                        .orElseThrow();
                Map<String, Object> issueRow = rows.stream()
                        .filter(row -> "REWARD_ISSUE".equals(text(row, "entry_type")))
                        .findFirst()
                        .orElseThrow();
                long firstEarn = rows.stream()
                        .filter(row -> "STAMP_EARN".equals(text(row, "entry_type")))
                        .mapToLong(row -> number(row, "account_sequence"))
                        .min()
                        .orElseThrow();
                assertThat(consume).hasSize(1);
                assertThat(issue).hasSize(1);
                assertThat(firstEarn).isLessThan(number(consumeRow, "account_sequence"));
                assertThat(number(consumeRow, "account_sequence")).isLessThan(number(issueRow, "account_sequence"));
                assertThat(uuid(consumeRow, "reward_id")).isEqualTo(uuid(reward, "id"));
                assertThat(uuid(issueRow, "reward_id")).isEqualTo(uuid(reward, "id"));
                assertThat(uuid(issueRow, "operation_id")).isEqualTo(uuid(consumeRow, "operation_id"));
                assertThat(uuid(reward, "issued_operation_id")).isEqualTo(uuid(consumeRow, "operation_id"));
            }
        }
    }

    private void assertRejected(Shop shop, Runnable call, LoyaltyErrorCode code) {
        FinancialState before = financialState(shop);
        int operations = operations(shop);
        int ledger = ledger(shop).size();
        int cycles = cycles(shop).size();
        int rewards = rewards(shop).size();
        int outbox = outboxCount(shop);
        Long balance = accounts(shop) == 0 ? null : balance(shop);
        Long version = accounts(shop) == 0 ? null : version(shop);
        assertThatThrownBy(call::run)
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(code);
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(operations(shop)).isEqualTo(operations);
        assertThat(ledger(shop)).hasSize(ledger);
        assertThat(cycles(shop)).hasSize(cycles);
        assertThat(rewards(shop)).hasSize(rewards);
        assertThat(outboxCount(shop)).isEqualTo(outbox);
        if (balance != null) {
            assertThat(balance(shop)).isEqualTo(balance);
            assertThat(version(shop)).isEqualTo(version);
        }
    }

    private void assertReused(Shop shop, StampPurchaseCommand command, StampPurchaseResult original) {
        FinancialState before = financialState(shop);
        int operations = operations(shop);
        assertThatThrownBy(() -> stamps.recordStampPurchase(command))
                .isInstanceOf(LoyaltyFailure.class)
                .hasMessage(LoyaltyErrorCode.IDEMPOTENCY_KEY_REUSED.name())
                .hasNoCause()
                .satisfies(error -> {
                    assertThat(error.toString()).doesNotContain(original.operationId().toString());
                    assertThat(error.toString()).doesNotContain(String.valueOf(original.responseSnapshot()));
                });
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(operations(shop)).isEqualTo(operations);
        System.out.println("RC002_PURCHASE gross=" + command.grossKopeks()
                + " units=" + command.paidCoffeeUnits()
                + " membership=" + command.membershipId()
                + " staff=" + command.staffUserId()
                + " location=" + command.locationId()
                + " accounts=" + before.accounts().size()
                + " cycles=" + before.cycles().size()
                + " rewards=" + before.rewards().size()
                + " ledger=" + before.ledger().size()
                + " operations=" + before.operations().size()
                + " outbox=" + before.outbox().size());
    }

    private void assertRewardReused(Shop shop, RewardRedemptionCommand command, RewardRedemptionResult original) {
        FinancialState before = financialState(shop);
        int operations = operations(shop);
        int ledgerSize = ledger(shop).size();
        int outbox = outboxCount(shop);
        long balanceBefore = balance(shop);
        long versionBefore = version(shop);
        assertThatThrownBy(() -> redemptions.redeemRewards(command))
                .isInstanceOf(LoyaltyFailure.class)
                .hasMessage(LoyaltyErrorCode.IDEMPOTENCY_KEY_REUSED.name())
                .hasNoCause()
                .satisfies(error -> {
                    assertThat(error.toString()).doesNotContain(original.operationId().toString());
                    assertThat(error.toString()).doesNotContain(original.accountId().toString());
                    assertThat(error.toString()).doesNotContain(String.valueOf(original.responseSnapshot()));
                });
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(operations(shop)).isEqualTo(operations);
        assertThat(ledger(shop)).hasSize(ledgerSize);
        assertThat(outboxCount(shop)).isEqualTo(outbox);
        assertThat(balance(shop)).isEqualTo(balanceBefore);
        assertThat(version(shop)).isEqualTo(versionBefore);
        assertThat(pending(shop)).isZero();
        System.out.println("RC002_REWARD rewards=" + command.rewardIds()
                + " membership=" + command.membershipId()
                + " staff=" + command.staffUserId()
                + " location=" + command.locationId()
                + " accounts=" + before.accounts().size()
                + " cycles=" + before.cycles().size()
                + " rewardRows=" + before.rewards().size()
                + " ledger=" + before.ledger().size()
                + " operations=" + before.operations().size()
                + " outbox=" + before.outbox().size());
    }

    private FinancialState financialState(Shop shop) {
        return new FinancialState(
                readRows("""
                        select id, organization_id, membership_id, asset_type, balance, version, created_at
                        from loyalty.account
                        where organization_id = ?
                        order by id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, account_id, membership_id, program_version_id,
                               ordinal, threshold, progress, status, created_at
                        from loyalty.stamp_cycle
                        where organization_id = ?
                        order by account_id, ordinal, id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, account_id, membership_id, stamp_cycle_id,
                               issued_operation_id, redeemed_operation_id, status, issued_at
                        from loyalty.reward
                        where organization_id = ?
                        order by id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, membership_id, operation_id, account_id, entry_type,
                               nominal_quantity, account_delta, lot_delta, points_lot_id, stamp_cycle_id,
                               reward_id, reverses_entry_id, related_entry_id, account_sequence
                        from loyalty.ledger_entry
                        where organization_id = ?
                        order by account_id, account_sequence, id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, membership_id, location_id, actor_user_id, program_version_id,
                               kind, status, gross_kopeks, cash_kopeks, original_operation_id,
                               idempotency_scope, idempotency_key, request_hash,
                               response_snapshot::text as response_snapshot, committed_at
                        from loyalty.operation
                        where organization_id = ?
                        order by id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, producer, aggregate_type, aggregate_id, event_type,
                               schema_version, payload::text as payload, correlation_id, published_at
                        from infrastructure.outbox_event
                        where organization_id = ?
                        order by id
                        """, shop.org()));
    }

    private List<Map<String, Object>> readRows(String sql, UUID organizationId) {
        return jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            int columns = rs.getMetaData().getColumnCount();
            for (int index = 1; index <= columns; index++) {
                row.put(rs.getMetaData().getColumnLabel(index), stable(rs.getObject(index)));
            }
            return row;
        }, organizationId);
    }

    private static Object stable(Object value) {
        if (value instanceof byte[] bytes) {
            return java.util.HexFormat.of().formatHex(bytes);
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant().toString();
        }
        if (value instanceof java.time.OffsetDateTime dateTime) {
            return dateTime.toInstant().toString();
        }
        return value;
    }

    private void assertStampLedger(
            Map<String, Object> row, UUID operationId, long sequence, String entryType,
            long delta, long nominal, UUID cycleId, UUID rewardId) {
        assertThat(uuid(row, "operation_id")).isEqualTo(operationId);
        assertThat(number(row, "account_sequence")).isEqualTo(sequence);
        assertThat(text(row, "entry_type")).isEqualTo(entryType);
        assertThat(number(row, "account_delta")).isEqualTo(delta);
        assertThat(number(row, "nominal_quantity")).isEqualTo(nominal);
        assertThat(uuid(row, "stamp_cycle_id")).isEqualTo(cycleId);
        assertThat(row.get("reward_id")).isEqualTo(rewardId);
        assertThat(row.get("points_lot_id")).isNull();
        assertThat(row.get("lot_delta")).isNull();
    }

    private void assertRedeemLinks(Shop shop, UUID operationId, List<UUID> rewardIds, long versionBefore) {
        List<Map<String, Object>> rows = ledger(shop).stream()
                .filter(row -> "REWARD_REDEEM".equals(text(row, "entry_type")))
                .toList();
        assertThat(rows).hasSize(rewardIds.size());
        List<UUID> seen = new ArrayList<>();
        long sequence = versionBefore;
        for (Map<String, Object> row : rows) {
            sequence++;
            assertThat(number(row, "account_sequence")).isEqualTo(sequence);
            assertThat(number(row, "account_delta")).isZero();
            assertThat(number(row, "nominal_quantity")).isEqualTo(1);
            assertThat(row.get("points_lot_id")).isNull();
            assertThat(uuid(row, "operation_id")).isEqualTo(operationId);
            UUID rewardId = uuid(row, "reward_id");
            assertThat(seen).doesNotContain(rewardId);
            seen.add(rewardId);
            Map<String, Object> reward = reward(rewardId);
            assertThat(uuid(row, "stamp_cycle_id")).isEqualTo(uuid(reward, "stamp_cycle_id"));
            assertThat(text(reward, "status")).isEqualTo("REDEEMED");
            assertThat(uuid(reward, "redeemed_operation_id")).isEqualTo(operationId);
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(rewardIds);
        assertThat(version(shop)).isEqualTo(versionBefore + rewardIds.size());
    }

    private void deny(Consumer<Shop> mutate, LoyaltyErrorCode code) {
        Shop shop = shopWith(5);
        mutate.accept(shop);
        assertRejected(shop, () -> stamps.recordStampPurchase(buy(shop, "denied", 1_000, 1)), code);
    }

    private String dump(Shop shop) {
        return "balance=" + balance(shop)
                + " version=" + version(shop)
                + " cycles=" + cycles(shop)
                + " rewards=" + rewards(shop)
                + " ledger=" + ledger(shop)
                + " operations=" + operations(shop)
                + " outbox=" + outboxCount(shop);
    }

    private Object finish(Future<?> future) throws Exception {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            return ex.getCause();
        }
    }

    private static String outcomeName(Object outcome) {
        if (outcome instanceof RewardRedemptionResult result) {
            return "success:" + result.operationId();
        }
        if (outcome instanceof LoyaltyFailure failure) {
            return failure.code().name();
        }
        return String.valueOf(outcome);
    }

    private StampPurchaseCommand buy(Shop shop, String key, long gross, int units) {
        return new StampPurchaseCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), key, gross, units);
    }

    private RewardRedemptionCommand redeem(Shop shop, String key, List<UUID> rewardIds) {
        return new RewardRedemptionCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), key, rewardIds);
    }

    private Shop shopWith(int threshold) {
        Shop shop = approvedShop();
        program(shop, 1, threshold);
        return shop;
    }

    private UUID program(Shop shop, int version, int threshold) {
        return jdbc.queryForObject("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, ?, 'STAMPS', cast(? as jsonb))
                returning id
                """, UUID.class, shop.org(), version,
                "{\"rulesSchemaVersion\":1,\"threshold\":" + threshold + "}");
    }

    private UUID programId(Shop shop, int version) {
        return jdbc.queryForObject("""
                select id from loyalty.program_version
                where organization_id = ? and version_number = ?
                """, UUID.class, shop.org(), version);
    }

    private UUID openAccount(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (?, ?, 'STAMPS')
                returning id
                """, UUID.class, shop.org(), shop.membership());
    }

    private Seed seedOpenCycle(Shop shop, UUID programVersionId, int threshold, long progress) {
        return seedCycle(shop, programVersionId, threshold, progress, "OPEN");
    }

    private Seed seedCycle(Shop shop, UUID programVersionId, int threshold, long progress, String status) {
        UUID account = openAccount(shop);
        UUID operationId = jdbc.queryForObject("""
                insert into loyalty.operation (
                    organization_id, membership_id, location_id, actor_user_id, program_version_id,
                    kind, status, gross_kopeks, cash_kopeks, committed_at
                ) values (?, ?, ?, ?, ?, 'PURCHASE', 'COMPLETED', 1000, 1000, clock_timestamp())
                returning id
                """, UUID.class, shop.org(), shop.membership(), shop.location(), shop.staff(), programVersionId);
        UUID cycleId = insertCycle(shop, account, programVersionId, 1, threshold, progress, status);
        jdbc.update("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, stamp_cycle_id, account_sequence
                ) values (?, ?, ?, ?, 'STAMP_EARN', ?, ?, ?, 1)
                """, shop.org(), shop.membership(), operationId, account, progress, progress, cycleId);
        return new Seed(account, cycleId, operationId);
    }

    private UUID insertCycle(
            Shop shop, UUID accountId, UUID programVersionId, long ordinal, int threshold,
            long progress, String status) {
        return jdbc.queryForObject("""
                insert into loyalty.stamp_cycle (
                    organization_id, account_id, membership_id, program_version_id,
                    ordinal, threshold, progress, status
                ) values (?, ?, ?, ?, ?, ?, ?, ?)
                returning id
                """, UUID.class, shop.org(), accountId, shop.membership(), programVersionId,
                ordinal, threshold, progress, status);
    }

    private void publishPoints(Shop shop, int version) {
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, ?, 'POINTS', cast(? as jsonb))
                """, shop.org(), version,
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}");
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

    private int operations(Shop shop) {
        return countSql("select count(*) from loyalty.operation where organization_id = ?", shop.org());
    }

    private int pending(Shop shop) {
        return countSql("""
                select count(*) from loyalty.operation
                where organization_id = ? and status = 'PENDING'
                """, shop.org());
    }

    private int outboxCount(Shop shop) {
        return countSql("select count(*) from infrastructure.outbox_event where organization_id = ?", shop.org());
    }

    private int accounts(Shop shop) {
        return countSql("""
                select count(*) from loyalty.account
                where organization_id = ? and asset_type = 'STAMPS'
                """, shop.org());
    }

    private int accountsFor(UUID membershipId) {
        return countSql("select count(*) from loyalty.account where membership_id = ?", membershipId);
    }

    private int pointsAccounts(Shop shop) {
        return countSql("""
                select count(*) from loyalty.account
                where organization_id = ? and asset_type = 'POINTS'
                """, shop.org());
    }

    private int count(Shop shop, String status) {
        return countSql("""
                select count(*) from loyalty.stamp_cycle
                where organization_id = ? and status = ?
                """, shop.org(), status);
    }

    private int countKind(Shop shop, String kind) {
        return countSql("""
                select count(*) from loyalty.operation
                where organization_id = ? and kind = ?
                """, shop.org(), kind);
    }

    private int countEntries(Shop shop, String entryType) {
        return countSql("""
                select count(*) from loyalty.ledger_entry
                where organization_id = ? and entry_type = ?
                """, shop.org(), entryType);
    }

    private long balance(Shop shop) {
        return jdbc.queryForObject("""
                select balance from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'STAMPS'
                """, Long.class, shop.org(), shop.membership());
    }

    private long version(Shop shop) {
        return jdbc.queryForObject("""
                select version from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'STAMPS'
                """, Long.class, shop.org(), shop.membership());
    }

    private List<Map<String, Object>> cycles(Shop shop) {
        return jdbc.queryForList("""
                select id, ordinal, status, progress, threshold, program_version_id
                from loyalty.stamp_cycle
                where organization_id = ?
                order by ordinal, id
                """, shop.org());
    }

    private Map<String, Object> cycle(UUID id) {
        return jdbc.queryForMap("""
                select id, ordinal, status, progress, threshold, program_version_id
                from loyalty.stamp_cycle where id = ?
                """, id);
    }

    private List<Map<String, Object>> rewards(Shop shop) {
        return jdbc.queryForList("""
                select id, status, stamp_cycle_id, issued_operation_id, redeemed_operation_id
                from loyalty.reward
                where organization_id = ?
                order by issued_at, id
                """, shop.org());
    }

    private Map<String, Object> reward(UUID id) {
        return jdbc.queryForMap("""
                select id, status, stamp_cycle_id, issued_operation_id, redeemed_operation_id
                from loyalty.reward where id = ?
                """, id);
    }

    private List<Map<String, Object>> ledger(Shop shop) {
        return jdbc.queryForList("""
                select operation_id, account_sequence, entry_type, account_delta, nominal_quantity,
                       lot_delta, stamp_cycle_id, reward_id, points_lot_id
                from loyalty.ledger_entry
                where organization_id = ?
                order by account_sequence
                """, shop.org());
    }

    private Map<String, Object> operation(UUID id) {
        return jdbc.queryForMap("""
                select kind, status, gross_kopeks, cash_kopeks, program_version_id, idempotency_scope,
                       response_snapshot::text as snapshot
                from loyalty.operation where id = ?
                """, id);
    }

    private int countSql(String sql, Object... args) {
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

    private static List<String> texts(List<Map<String, Object>> rows, String column) {
        List<String> values = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            values.add(text(row, column));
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

    private static long sumOf(List<Map<String, Object>> rows, String entryType) {
        long total = 0;
        for (Map<String, Object> row : rows) {
            if (entryType.equals(text(row, "entry_type"))) {
                total += number(row, "account_delta");
            }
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

    private void waitUntil(BooleanSupplier condition, java.util.function.Supplier<String> detail) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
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

    private String barrierEvidence() {
        return String.join("\n", blockers());
    }

    private List<String> blockers() {
        return jdbc.queryForList("""
                select pid::text || ' blocked-by ' || pg_blocking_pids(pid)::text
                       || ' xact ' || coalesce(xact_start::text, '')
                       || ' query ' || left(regexp_replace(query, '\\s+', ' ', 'g'), 180)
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

    private Shop approvedShop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "s" + suffix, PASSWORD_HASH);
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

    private record Shop(UUID org, UUID staff, UUID customer, UUID membership, UUID location) {
    }

    private record FinancialState(
            List<Map<String, Object>> accounts,
            List<Map<String, Object>> cycles,
            List<Map<String, Object>> rewards,
            List<Map<String, Object>> ledger,
            List<Map<String, Object>> operations,
            List<Map<String, Object>> outbox) {
    }

    private record Seed(UUID accountId, UUID cycleId, UUID operationId) {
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
