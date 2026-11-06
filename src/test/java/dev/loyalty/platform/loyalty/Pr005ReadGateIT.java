package dev.loyalty.platform.loyalty;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;

import javax.sql.DataSource;

import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.gate.CommandInspection;
import dev.loyalty.platform.loyalty.gate.LoyaltyReadGate;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.program.ResolvedProgram;
import dev.loyalty.platform.loyalty.rules.PointsRules;
import dev.loyalty.platform.loyalty.rules.StampRules;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr005ReadGateIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String POINTS_V1 = "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}";
    private static final String POINTS_V2 = "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}";
    private static final String STAMPS_V1 = "{\"rulesSchemaVersion\":1,\"threshold\":5}";
    private static final String STAMPS_V2 = "{\"rulesSchemaVersion\":1,\"threshold\":7}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    LoyaltyReadGate gate;

    @Test
    void postgres17AndFlywayBaselineArePresent() {
        String version = jdbc.queryForObject("select version()", String.class);
        System.out.println("PR005_PG_VERSION " + version);
        assertThat(version).contains("PostgreSQL 17");
        assertThat(jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
    }

    @Test
    void pointsInspectionSelectsLatestSameModeVersionWithoutWriting() {
        Shop shop = approvedShop();
        program(shop.org(), 2, "POINTS", POINTS_V2);
        program(shop.org(), 1, "POINTS", POINTS_V1);
        PointsPurchaseCommand command = points(shop, "points-key");
        EffectCounts before = effects();

        CommandInspection inspection = inTx(() -> gate.inspect(command));

        assertThat(inspection.scope()).isEqualTo(IdempotencyScopes.PURCHASE_POINTS);
        assertThat(inspection.program().versionNumber()).isEqualTo(2);
        assertThat(inspection.program().programType()).isEqualTo("POINTS");
        assertThat(((PointsRules) inspection.program().rules()).pointsLifetimeDays()).isEqualTo(180);
        assertThat(inspection.program().rules()).isInstanceOf(PointsRules.class);
        assertThat(((PointsRules) inspection.program().rules()).cashbackPercent()).isEqualTo(5);
        assertThat(((PointsRules) inspection.program().rules()).maxRedemptionPercent()).isEqualTo(50);
        assertThat(inspection.requestHash()).isEqualTo(CanonicalRequestHasher.hash(command));
        assertThat(effects()).isEqualTo(before);
    }

    @Test
    void stampInspectionKeepsLatestThresholdAndRewardOrderDoesNotMatter() {
        Shop shop = approvedShop();
        UUID latest = program(shop.org(), 2, "STAMPS", STAMPS_V2);
        program(shop.org(), 1, "STAMPS", STAMPS_V1);
        StampPurchaseCommand purchase = stamps(shop, "stamp-key", 3);
        UUID firstReward = UUID.randomUUID();
        UUID secondReward = UUID.randomUUID();
        RewardRedemptionCommand forward = rewards(shop, "reward-key", firstReward, secondReward);
        RewardRedemptionCommand reversed = rewards(shop, "reward-key", secondReward, firstReward);
        EffectCounts before = effects();

        CommandInspection purchaseInspection = inTx(() -> gate.inspect(purchase));
        CommandInspection forwardInspection = inTx(() -> gate.inspect(forward));
        CommandInspection reversedInspection = inTx(() -> gate.inspect(reversed));
        ResolvedProgram account = inTx(() -> gate.inspect(account(shop, "STAMPS")));

        assertThat(purchaseInspection.program().id()).isEqualTo(latest);
        assertThat(((StampRules) purchaseInspection.program().rules()).threshold()).isEqualTo(7);
        assertThat(purchaseInspection.scope()).isEqualTo(IdempotencyScopes.PURCHASE_STAMPS);
        assertThat(purchaseInspection.requestHash()).isEqualTo(CanonicalRequestHasher.hash(purchase));
        assertThat(forwardInspection.scope()).isEqualTo(IdempotencyScopes.REWARD_ONLY);
        assertThat(forwardInspection.requestHash()).isEqualTo(reversedInspection.requestHash());
        assertThat(account.id()).isEqualTo(latest);
        assertThat(effects()).isEqualTo(before);
    }

    @Test
    void missingProgramCrossModeAndInvalidRulesRejectWithoutWrites() {
        Shop missing = approvedShop();
        assertDenied(() -> gate.inspect(points(missing, "missing")), LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED);

        Shop switched = approvedShop();
        program(switched.org(), 1, "POINTS", POINTS_V1);
        program(switched.org(), 2, "STAMPS", STAMPS_V2);
        assertDenied(() -> gate.inspect(points(switched, "switch")), LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
        assertDenied(() -> gate.inspect(stamps(switched, "switch", 1)), LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);

        Shop invalid = approvedShop();
        program(invalid.org(), 1, "POINTS", "{\"earn\":1}");
        program(invalid.org(), 2, "POINTS", POINTS_V2);
        assertDenied(() -> gate.inspect(points(invalid, "bad-rules")), LoyaltyErrorCode.INVALID_RULES);
    }

    @Test
    void commandModeMustMatchLatestProgram() {
        Shop stamps = approvedShop();
        program(stamps.org(), 1, "STAMPS", STAMPS_V1);
        assertDenied(() -> gate.inspect(points(stamps, "mode")), LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        assertDenied(() -> gate.inspect(account(stamps, "POINTS")), LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);

        Shop points = approvedShop();
        program(points.org(), 1, "POINTS", POINTS_V2);
        assertDenied(() -> gate.inspect(stamps(points, "mode", 1)), LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        assertDenied(() -> gate.inspect(rewards(points, "mode", UUID.randomUUID())), LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        assertDenied(() -> gate.inspect(account(points, "WALLET")), LoyaltyErrorCode.INVALID_COMMAND);
    }

    @Test
    void ownerStatusDenialsLeaveLoyaltyAndOutboxUntouched() {
        assertDenied(approvedShop(), shop -> jdbc.update(
                "update organizations.organization set approval_status = 'SUBMITTED', updated_at = clock_timestamp() where id = ?",
                shop.org()), LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        assertDenied(approvedShop(), shop -> jdbc.update(
                "update organizations.organization set approval_status = 'REJECTED', updated_at = clock_timestamp() where id = ?",
                shop.org()), LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        assertDenied(approvedShop(), shop -> jdbc.update("""
                update organizations.organization
                set approval_status = 'SUSPENDED', updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.org()), LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        assertDenied(approvedShop(), shop -> jdbc.update(
                "update organizations.location set lifecycle_status = 'NEW', updated_at = clock_timestamp() where id = ?",
                shop.location()), LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        assertDenied(approvedShop(), shop -> jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.location()), LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        assertDenied(approvedShop(), shop -> jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'CUSTOMER_REQUEST', version = version + 1
                where id = ?
                """, shop.membership()), LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE);
        assertDenied(approvedShop(), shop -> jdbc.update("""
                update customers.customer
                set status = 'ANONYMIZED', phone_lookup_hmac = null, phone_ciphertext = null,
                    phone_crypto_key_version = null, phone_verified_at = null, display_name = null,
                    updated_at = clock_timestamp()
                where id = ?
                """, shop.customer()), LoyaltyErrorCode.CUSTOMER_NOT_ACTIVE);
        assertDenied(approvedShop(), shop -> jdbc.update(
                "update identity.staff_user set status = 'DISABLED', updated_at = clock_timestamp() where id = ?",
                shop.staff()), LoyaltyErrorCode.STAFF_NOT_ACTIVE);
        assertDenied(approvedShop(), shop -> jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.org(), shop.staff()), LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
        assertDenied(approvedShop(), shop -> {
            jdbc.update("""
                    update organizations.location_assignment
                    set status = 'INACTIVE', deactivated_at = clock_timestamp()
                    where organization_id = ? and staff_user_id = ? and location_id = ?
                    """, shop.org(), shop.staff(), shop.location());
            jdbc.update("""
                    insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                    values (?, ?, 'ADMIN', 'ACTIVE')
                    """, shop.org(), shop.staff());
        }, LoyaltyErrorCode.LOCATION_ASSIGNMENT_REQUIRED);
    }

    @Test
    void adminRoleWithoutBaristaAssignmentIsDenied() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = staff(suffix);
        UUID org = approvedOrganization(staff, suffix);
        UUID location = activeLocation(org);
        UUID customer = customer();
        UUID membership = membership(org, customer);
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'ADMIN', 'ACTIVE')
                """, org, staff);
        Shop shop = new Shop(org, staff, customer, membership, location);
        program(org, 1, "POINTS", POINTS_V2);
        assertDenied(() -> gate.inspect(points(shop, "admin-only")), LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
    }

    @Test
    void crossTenantIdentifiersAndSameInnDoNotCrossRules() {
        Shop left = approvedShop();
        Shop right = approvedShop();
        UUID leftProgram = program(left.org(), 1, "POINTS", POINTS_V2);
        program(right.org(), 9, "STAMPS", STAMPS_V2);
        assertThat(left.org()).isNotEqualTo(right.org());

        assertDenied(() -> gate.inspect(new PointsPurchaseCommand(
                left.org(), left.location(), right.membership(), left.staff(), "cross-member", 100L, 0L)),
                LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE);
        assertDenied(() -> gate.inspect(new PointsPurchaseCommand(
                left.org(), right.location(), left.membership(), left.staff(), "cross-location", 100L, 0L)),
                LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        assertDenied(() -> gate.inspect(new PointsPurchaseCommand(
                left.org(), left.location(), left.membership(), right.staff(), "cross-staff", 100L, 0L)),
                LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
        assertDenied(() -> gate.inspect(new PointsPurchaseCommand(
                UUID.randomUUID(), left.location(), left.membership(), left.staff(), "missing-org", 100L, 0L)),
                LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);

        EffectCounts before = effects();
        CommandInspection inspection = inTx(() -> gate.inspect(points(left, "own-tenant")));
        assertThat(inspection.program().id()).isEqualTo(leftProgram);
        assertThat(inspection.program().programType()).isEqualTo("POINTS");
        assertThat(effects()).isEqualTo(before);
    }

    @Test
    void inspectDoesNotOpenItsOwnTransaction() {
        Shop shop = approvedShop();
        program(shop.org(), 1, "POINTS", POINTS_V2);
        EffectCounts before = effects();

        assertThatThrownBy(() -> gate.inspect(points(shop, "outside")))
                .isInstanceOf(IllegalStateException.class);
        var readOnly = LoyaltyTransactions.callerWriteTransaction(transactions);
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.executeWithoutResult(status -> gate.inspect(points(shop, "readonly"))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(effects()).isEqualTo(before);
    }

    @Test
    @Timeout(20)
    void inspectionHoldsOrganizationShareLockUntilTheCallerCommits() throws Exception {
        Shop shop = approvedShop();
        UUID version = program(shop.org(), 1, "POINTS", POINTS_V2);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CommandInspection> future = executor.submit(() -> inTx(() -> {
                CommandInspection inspection = gate.inspect(points(shop, "lock-key"));
                inside.countDown();
                if (!await(release)) {
                    throw new IllegalStateException("lock release timed out");
                }
                return inspection;
            }));
            assertThat(await(inside)).isTrue();
            try (Connection other = dataSource.getConnection();
                 PreparedStatement statement = other.prepareStatement(
                         "select id from organizations.organization where id = ? for update nowait")) {
                statement.setObject(1, shop.org());
                assertThatThrownBy(statement::executeQuery)
                        .extracting(Pr005ReadGateIT::sqlState)
                        .isEqualTo("55P03");
            }
            release.countDown();
            CommandInspection inspection = future.get(10, TimeUnit.SECONDS);
            assertThat(inspection.program().id()).isEqualTo(version);
            try (Connection other = dataSource.getConnection();
                 PreparedStatement statement = other.prepareStatement(
                         "select id from organizations.organization where id = ? for update nowait")) {
                statement.setObject(1, shop.org());
                try (ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            assertThat(effects().operation()).isZero();
            assertThat(effects().outbox()).isZero();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private void assertDenied(Shop shop, java.util.function.Consumer<Shop> mutate, LoyaltyErrorCode code) {
        program(shop.org(), 1, "POINTS", POINTS_V2);
        mutate.accept(shop);
        assertDenied(() -> gate.inspect(points(shop, "denied")), code);
    }

    private void assertDenied(Runnable action, LoyaltyErrorCode code) {
        EffectCounts before = effects();
        assertThatThrownBy(() -> inTx(action))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(code);
        assertThat(effects()).isEqualTo(before);
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private <T> T inTx(java.util.function.Supplier<T> work) {
        return LoyaltyTransactions.callerWriteTransaction(transactions).execute(status -> work.get());
    }

    private void inTx(Runnable work) {
        LoyaltyTransactions.callerWriteTransaction(transactions).executeWithoutResult(status -> work.run());
    }

    private Shop approvedShop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = staff(suffix);
        UUID org = approvedOrganization(staff, suffix);
        UUID location = activeLocation(org);
        UUID customer = customer();
        UUID membership = membership(org, customer);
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

    private UUID staff(String suffix) {
        return jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "a" + suffix, PASSWORD_HASH);
    }

    private UUID approvedOrganization(UUID staff, String suffix) {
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
        return org;
    }

    private UUID activeLocation(UUID org) {
        return jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Shop', 'Street 1', 'ACTIVE')
                returning id
                """, UUID.class, org);
    }

    private UUID customer() {
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        return jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
    }

    private UUID membership(UUID org, UUID customer) {
        return jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
                """, UUID.class, org, customer);
    }

    private UUID program(UUID org, int version, String type, String rules) {
        return jdbc.queryForObject("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, ?, ?, cast(? as jsonb))
                returning id
                """, UUID.class, org, version, type, rules);
    }

    private PointsPurchaseCommand points(Shop shop, String key) {
        return new PointsPurchaseCommand(shop.org(), shop.location(), shop.membership(), shop.staff(), key, 50_000L, 0L);
    }

    private StampPurchaseCommand stamps(Shop shop, String key, int units) {
        return new StampPurchaseCommand(shop.org(), shop.location(), shop.membership(), shop.staff(), key, 50_000L, units);
    }

    private RewardRedemptionCommand rewards(Shop shop, String key, UUID... rewardIds) {
        return new RewardRedemptionCommand(
                shop.org(), shop.location(), shop.membership(), shop.staff(), key, Arrays.asList(rewardIds));
    }

    private AccountStateQuery account(Shop shop, String assetType) {
        return new AccountStateQuery(shop.org(), shop.location(), shop.membership(), shop.staff(), assetType);
    }

    private EffectCounts effects() {
        return new EffectCounts(
                count("loyalty.operation"),
                count("loyalty.account"),
                count("loyalty.ledger_entry"),
                count("loyalty.points_lot"),
                count("loyalty.stamp_cycle"),
                count("loyalty.reward"),
                count("infrastructure.outbox_event"));
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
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

    private record EffectCounts(
            int operation, int account, int ledger, int lot, int cycle, int reward, int outbox) {
    }
}
