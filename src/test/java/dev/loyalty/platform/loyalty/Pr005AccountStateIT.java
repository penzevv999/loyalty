package dev.loyalty.platform.loyalty;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import dev.loyalty.platform.loyalty.api.AccountState;
import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.LoyaltyCommandService;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.application.JdbcLoyaltyCommandService;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr005AccountStateIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String POINTS_RULES =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}";
    private static final String STAMP_RULES = "{\"rulesSchemaVersion\":1,\"threshold\":7}";
    private static final String INVALID_POINTS_RULES =
            "{\"rulesSchemaVersion\":1,\"cashbackPercent\":0,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    LoyaltyCommandService commands;

    @Test
    void read01PointsAccountReturnsTheStoredProjection() {
        assertThat(commands).isInstanceOf(JdbcLoyaltyCommandService.class);
        Shop shop = shop("POINTS", POINTS_RULES);
        seedLedger(shop, "POINTS", "POINTS_EARN", 25L);
        FinancialState before = financialState(shop);

        AccountState state = commands.getAccountState(query(shop, "POINTS"));

        assertMatchesStoredRow(shop, "POINTS", state);
        assertThat(state.organizationId()).isEqualTo(shop.org());
        assertThat(state.membershipId()).isEqualTo(shop.membership());
        assertThat(state.assetType()).isEqualTo("POINTS");
        assertThat(state.balance()).isEqualTo(25L);
        assertThat(state.version()).isEqualTo(1L);
        assertThat(financialState(shop)).isEqualTo(before);
    }

    @Test
    void read02StampsAccountReturnsTheStoredProjection() {
        Shop shop = shop("STAMPS", STAMP_RULES);
        seedLedger(shop, "STAMPS", "STAMP_EARN", 4L);
        FinancialState before = financialState(shop);

        AccountState state = commands.getAccountState(query(shop, "STAMPS"));

        assertMatchesStoredRow(shop, "STAMPS", state);
        assertThat(state.assetType()).isEqualTo("STAMPS");
        assertThat(state.balance()).isEqualTo(4L);
        assertThat(state.version()).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select program_type from loyalty.program_version where organization_id = ?",
                String.class, shop.org())).isEqualTo("STAMPS");
        assertThat(financialState(shop)).isEqualTo(before);
    }

    @Test
    void read03MissingAccountIsVirtualZeroAndInsertsNothing() {
        Shop shop = shop("POINTS", POINTS_RULES);
        FinancialState before = financialState(shop);
        assertThat(before.accounts()).isEmpty();

        AccountState first = commands.getAccountState(query(shop, "POINTS"));
        AccountState second = commands.getAccountState(query(shop, "POINTS"));

        assertThat(first.accountId()).isNull();
        assertThat(first.balance()).isZero();
        assertThat(first.version()).isZero();
        assertThat(first.organizationId()).isEqualTo(shop.org());
        assertThat(first.membershipId()).isEqualTo(shop.membership());
        assertThat(first.assetType()).isEqualTo("POINTS");
        assertThat(second).isEqualTo(first);
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(accounts(shop)).isEmpty();
    }

    @Test
    void read04EligibilityDenialsDoNotRevealOrChangeFinancialState() {
        assertStatusDenial(shop -> jdbc.update(
                "update organizations.organization set approval_status = 'SUSPENDED', updated_at = clock_timestamp(), version = version + 1 where id = ?",
                shop.org()), LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        assertStatusDenial(shop -> jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(), updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.location()), LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        assertStatusDenial(shop -> jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'CUSTOMER_REQUEST', version = version + 1
                where id = ?
                """, shop.membership()), LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE);
        assertStatusDenial(shop -> jdbc.update("""
                update customers.customer
                set status = 'ANONYMIZED', phone_lookup_hmac = null, phone_ciphertext = null,
                    phone_crypto_key_version = null, phone_verified_at = null, display_name = null,
                    updated_at = clock_timestamp()
                where id = ?
                """, shop.customer()), LoyaltyErrorCode.CUSTOMER_NOT_ACTIVE);
        assertStatusDenial(shop -> jdbc.update(
                "update identity.staff_user set status = 'DISABLED', updated_at = clock_timestamp() where id = ?",
                shop.staff()), LoyaltyErrorCode.STAFF_NOT_ACTIVE);
        assertStatusDenial(shop -> jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.org(), shop.staff()), LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
        assertStatusDenial(shop -> jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, shop.org(), shop.staff(), shop.location()), LoyaltyErrorCode.LOCATION_ASSIGNMENT_REQUIRED);

        Shop home = shop("POINTS", POINTS_RULES);
        Shop other = shop("POINTS", POINTS_RULES);
        seedLedger(other, "POINTS", "POINTS_EARN", 77L);
        UUID foreignAccount = accountId(other, "POINTS");
        FinancialState homeBefore = financialState(home);
        FinancialState otherBefore = financialState(other);

        assertDenied(new AccountStateQuery(
                home.org(), other.location(), home.membership(), home.staff(), "POINTS"),
                LoyaltyErrorCode.LOCATION_NOT_ACTIVE, foreignAccount, home, other);
        assertDenied(new AccountStateQuery(
                home.org(), home.location(), other.membership(), home.staff(), "POINTS"),
                LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE, foreignAccount, home, other);
        assertDenied(new AccountStateQuery(
                other.org(), other.location(), other.membership(), home.staff(), "POINTS"),
                LoyaltyErrorCode.BARISTA_ROLE_REQUIRED, foreignAccount, home, other);
        assertDenied(new AccountStateQuery(
                UUID.randomUUID(), home.location(), home.membership(), home.staff(), "POINTS"),
                LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED, foreignAccount, home, other);

        assertThat(financialState(home)).isEqualTo(homeBefore);
        assertThat(financialState(other)).isEqualTo(otherBefore);
        assertThat(otherBefore.accounts().get(0).get("balance")).isEqualTo(77L);
    }

    @Test
    void read05ProgramFailuresCreateNoAccount() {
        Shop missing = approvedShop();
        assertProgramDenied(missing, "POINTS", LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED);

        Shop invalid = shop("POINTS", INVALID_POINTS_RULES);
        assertProgramDenied(invalid, "POINTS", LoyaltyErrorCode.INVALID_RULES);

        Shop stamps = shop("STAMPS", STAMP_RULES);
        assertProgramDenied(stamps, "POINTS", LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);

        Shop points = shop("POINTS", POINTS_RULES);
        assertProgramDenied(points, "STAMPS", LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);

        Shop mixed = approvedShop();
        program(mixed.org(), 1, "POINTS", POINTS_RULES);
        program(mixed.org(), 2, "STAMPS", STAMP_RULES);
        assertProgramDenied(mixed, "POINTS", LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
        assertProgramDenied(mixed, "STAMPS", LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);

        Shop syntax = shop("POINTS", POINTS_RULES);
        FinancialState before = financialState(syntax);
        assertThatThrownBy(() -> commands.getAccountState(query(syntax, "WALLET")))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INVALID_COMMAND);
        assertThat(financialState(syntax)).isEqualTo(before);
        assertThat(accounts(syntax)).isEmpty();
    }

    @Test
    void read06FinancialSnapshotDetectsExistingRowChanges() {
        Shop shop = shop("POINTS", POINTS_RULES);
        seedLedger(shop, "POINTS", "POINTS_EARN", 25L);
        FinancialState before = financialState(shop);
        assertThat(before.accounts()).hasSize(1);
        assertThat(before.ledger()).hasSize(1);
        assertThat(before.operations()).hasSize(1);
        assertThat(before.lots()).isEmpty();
        assertThat(before.cycles()).isEmpty();
        assertThat(before.rewards()).isEmpty();
        assertThat(before.outbox()).isEmpty();

        commands.getAccountState(query(shop, "POINTS"));

        FinancialState after = financialState(shop);
        assertThat(after).isEqualTo(before);
        assertThat(after.accounts().get(0).get("balance")).isEqualTo(25L);
        assertThat(after.accounts().get(0).get("version")).isEqualTo(1L);
        assertThat(after.ledger().get(0).get("account_sequence")).isEqualTo(1L);
        assertThat(after.operations().get(0).get("status")).isEqualTo("COMPLETED");
    }

    @Test
    void read07RepeatedReadsStayStableWithoutMutations() {
        Shop shop = shop("STAMPS", STAMP_RULES);
        seedLedger(shop, "STAMPS", "STAMP_EARN", 4L);
        FinancialState before = financialState(shop);
        AccountState first = commands.getAccountState(query(shop, "STAMPS"));

        AccountState second = commands.getAccountState(query(shop, "STAMPS"));
        AccountState third = commands.getAccountState(query(shop, "STAMPS"));

        assertThat(second).isEqualTo(first);
        assertThat(third).isEqualTo(first);
        assertThat(financialState(shop)).isEqualTo(before);
    }

    @Test
    void read08ExpiredUnmaterializedPointsReturnTheStoredBalance() {
        Shop shop = shop("POINTS", POINTS_RULES);
        UUID account = openAccount(shop, "POINTS");
        UUID origin = completedOperation(shop);
        OffsetDateTime expiredAt = jdbc.queryForObject(
                "select clock_timestamp() - interval '2 days'", OffsetDateTime.class);
        UUID lot = jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 40, 40, ?, 'ACTIVE')
                returning id
                """, UUID.class, shop.org(), account, shop.membership(), origin, expiredAt);
        jdbc.update("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, account_sequence)
                values (?, ?, ?, ?, 'POINTS_EARN', 40, 40, 1)
                """, shop.org(), shop.membership(), origin, account);
        assertThat(jdbc.queryForObject(
                "select expires_at < clock_timestamp() from loyalty.points_lot where id = ?",
                Boolean.class, lot)).isTrue();
        FinancialState before = financialState(shop);
        assertThat(before.lots()).hasSize(1);
        assertThat(before.lots().get(0).get("remaining_quantity")).isEqualTo(40L);
        assertThat(before.lots().get(0).get("state")).isEqualTo("ACTIVE");
        assertThat(before.operations()).extracting(row -> row.get("kind")).containsExactly("ADJUST");

        AccountState state = commands.getAccountState(query(shop, "POINTS"));

        assertMatchesStoredRow(shop, "POINTS", state);
        assertThat(state.accountId()).isEqualTo(account);
        assertThat(state.balance()).isEqualTo(40L);
        assertThat(state.version()).isEqualTo(1L);
        FinancialState after = financialState(shop);
        assertThat(after).isEqualTo(before);
        assertThat(after.operations()).extracting(row -> row.get("kind")).doesNotContain("EXPIRE");
        assertThat(after.ledger()).hasSize(1);
        assertThat(after.outbox()).isEmpty();
    }

    @Test
    void accountStateRefusesAnAmbientTransaction() {
        Shop shop = shop("POINTS", POINTS_RULES);
        FinancialState before = financialState(shop);
        AccountStateQuery query = query(shop, "POINTS");

        LoyaltyTransactions.callerWriteTransaction(transactions).executeWithoutResult(status ->
                assertThatThrownBy(() -> commands.getAccountState(query))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Account state requires its own transaction and cannot join an ambient transaction"));
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        readOnly.executeWithoutResult(status ->
                assertThatThrownBy(() -> commands.getAccountState(query))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Account state requires its own transaction and cannot join an ambient transaction"));

        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(accounts(shop)).isEmpty();
    }

    private void assertStatusDenial(java.util.function.Consumer<Shop> mutate, LoyaltyErrorCode code) {
        Shop shop = shop("POINTS", POINTS_RULES);
        seedLedger(shop, "POINTS", "POINTS_EARN", 9L);
        UUID stored = accountId(shop, "POINTS");
        mutate.accept(shop);
        FinancialState before = financialState(shop);
        assertDenied(query(shop, "POINTS"), code, stored, shop);
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(before.accounts()).hasSize(1);
        assertThat(before.accounts().get(0).get("balance")).isEqualTo(9L);
        assertThat(before.accounts().get(0).get("version")).isEqualTo(1L);
    }

    private void assertProgramDenied(Shop shop, String assetType, LoyaltyErrorCode code) {
        FinancialState before = financialState(shop);
        assertThatThrownBy(() -> commands.getAccountState(query(shop, assetType)))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(code);
        assertThat(financialState(shop)).isEqualTo(before);
        assertThat(accounts(shop)).isEmpty();
    }

    private void assertDenied(AccountStateQuery query, LoyaltyErrorCode code, UUID hiddenAccount, Shop... shops) {
        List<FinancialState> before = new ArrayList<>();
        for (Shop shop : shops) {
            before.add(financialState(shop));
        }
        Throwable thrown = catchThrowable(() -> commands.getAccountState(query));
        assertThat(thrown).isInstanceOf(LoyaltyFailure.class);
        assertThat(((LoyaltyFailure) thrown).code()).isEqualTo(code);
        assertThat(thrown.toString()).doesNotContain(hiddenAccount.toString()).doesNotContain("77");
        for (int index = 0; index < shops.length; index++) {
            assertThat(financialState(shops[index])).isEqualTo(before.get(index));
        }
    }

    private void assertMatchesStoredRow(Shop shop, String assetType, AccountState state) {
        Map<String, Object> row = jdbc.queryForMap("""
                select id, organization_id, membership_id, asset_type, balance, version
                from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = ?
                """, shop.org(), shop.membership(), assetType);
        assertThat(state.accountId()).isEqualTo(row.get("id"));
        assertThat(state.organizationId()).isEqualTo(row.get("organization_id"));
        assertThat(state.membershipId()).isEqualTo(row.get("membership_id"));
        assertThat(state.assetType()).isEqualTo(row.get("asset_type"));
        assertThat(state.balance()).isEqualTo(((Number) row.get("balance")).longValue());
        assertThat(state.version()).isEqualTo(((Number) row.get("version")).longValue());
    }

    private void seedLedger(Shop shop, String assetType, String entryType, long amount) {
        UUID account = openAccount(shop, assetType);
        UUID origin = completedOperation(shop);
        jdbc.update("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, account_sequence)
                values (?, ?, ?, ?, ?, ?, ?, 1)
                """, shop.org(), shop.membership(), origin, account, entryType, amount, amount);
    }

    private UUID openAccount(Shop shop, String assetType) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (?, ?, ?)
                returning id
                """, UUID.class, shop.org(), shop.membership(), assetType);
    }

    private UUID completedOperation(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.operation (organization_id, membership_id, kind, status, committed_at)
                values (?, ?, 'ADJUST', 'COMPLETED', clock_timestamp())
                returning id
                """, UUID.class, shop.org(), shop.membership());
    }

    private UUID accountId(Shop shop, String assetType) {
        return jdbc.queryForObject("""
                select id from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = ?
                """, UUID.class, shop.org(), shop.membership(), assetType);
    }

    private List<Map<String, Object>> accounts(Shop shop) {
        return financialState(shop).accounts();
    }

    private Shop shop(String programType, String rules) {
        Shop shop = approvedShop();
        program(shop.org(), 1, programType, rules);
        return shop;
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

    private AccountStateQuery query(Shop shop, String assetType) {
        return new AccountStateQuery(shop.org(), shop.location(), shop.membership(), shop.staff(), assetType);
    }

    private FinancialState financialState(Shop shop) {
        return new FinancialState(
                readRows("""
                        select id, organization_id, membership_id, asset_type, balance, version, created_at
                        from loyalty.account
                        where organization_id = ?
                        order by membership_id, asset_type, id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, account_id, membership_id, origin_operation_id,
                               original_quantity, remaining_quantity, expires_at, state, created_at
                        from loyalty.points_lot
                        where organization_id = ?
                        order by account_id, id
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
                               reward_id, reverses_entry_id, related_entry_id, account_sequence, created_at
                        from loyalty.ledger_entry
                        where organization_id = ?
                        order by account_id, account_sequence, id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, membership_id, location_id, actor_user_id, program_version_id,
                               kind, status, gross_kopeks, cash_kopeks, original_operation_id, cancel_reason,
                               idempotency_scope, idempotency_key, request_hash,
                               response_snapshot::text as response_snapshot, committed_at, created_at
                        from loyalty.operation
                        where organization_id = ?
                        order by id
                        """, shop.org()),
                readRows("""
                        select id, organization_id, producer, aggregate_type, aggregate_id, event_type,
                               schema_version, payload::text as payload, correlation_id, published_at, created_at
                        from infrastructure.outbox_event
                        where organization_id = ?
                        order by id
                        """, shop.org()));
    }

    private List<Map<String, Object>> readRows(String sql, UUID organizationId) {
        return jdbc.query(sql, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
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
        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.toInstant().toString();
        }
        return value;
    }

    private record Shop(UUID org, UUID staff, UUID customer, UUID membership, UUID location) {
    }

    private record FinancialState(
            List<Map<String, Object>> accounts,
            List<Map<String, Object>> lots,
            List<Map<String, Object>> cycles,
            List<Map<String, Object>> rewards,
            List<Map<String, Object>> ledger,
            List<Map<String, Object>> operations,
            List<Map<String, Object>> outbox) {
    }
}
