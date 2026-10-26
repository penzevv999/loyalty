package dev.loyalty.platform.webcard;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Inserts one synthetic cafe for the local web card. It does not run in production.
 */
@Component
@Profile("local")
public class LocalDemoCardSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LocalDemoCardSeeder.class);
    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final UUID STAFF = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID CUSTOMER = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID PROGRAM = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID STAMP_ACCOUNT = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final UUID POINTS_ACCOUNT = UUID.fromString("77777777-7777-4777-8777-777777777777");

    private final Environment environment;
    private final LoyaltyChannelProperties channels;
    private final JdbcTemplate jdbc;

    public LocalDemoCardSeeder(
            Environment environment, LoyaltyChannelProperties channels, JdbcTemplate jdbc) {
        this.environment = environment;
        this.channels = channels;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (environment.matchesProfiles("prod") || !channels.getWeb().isEnabled()) {
            return;
        }
        UUID organizationId = channels.getWeb().getSubject().getOrganizationId();
        UUID membershipId = channels.getWeb().getSubject().getMembershipId();
        if (organizationId == null || membershipId == null) {
            return;
        }
        Integer existing = jdbc.queryForObject(
                "select count(*) from organizations.organization where id = ?", Integer.class, organizationId);
        if (existing != null && existing > 0) {
            return;
        }
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        java.util.Arrays.fill(hmac, (byte) 1);
        java.util.Arrays.fill(cipher, (byte) 2);
        jdbc.update("""
                insert into identity.staff_user (id, username_normalized, password_hash)
                values (?, 'webcarddemo', ?)
                """, STAFF, PASSWORD_HASH);
        jdbc.update("""
                insert into organizations.organization
                    (id, inn, legal_name, display_name, contact_name, contact_email, timezone_id,
                     applicant_user_id, approval_status, approved_by, approved_at)
                values (?, '7700000000', 'ООО Северная чашка', 'Северная чашка', 'Демо',
                        'demo-card@example.invalid', 'Europe/Moscow', ?, 'APPROVED', ?, clock_timestamp())
                """, organizationId, STAFF, STAFF);
        jdbc.update("""
                insert into customers.customer
                    (id, phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, ?, 1, clock_timestamp(), 'ACTIVE')
                """, CUSTOMER, hmac, cipher);
        jdbc.update("""
                insert into customers.membership (id, organization_id, customer_id, state)
                values (?, ?, ?, 'ACTIVE')
                """, membershipId, organizationId, CUSTOMER);
        jdbc.update("""
                insert into loyalty.program_version (id, organization_id, version_number, program_type, rules)
                values (?, ?, 1, 'STAMPS', cast(? as jsonb))
                """, PROGRAM, organizationId, "{\"rulesSchemaVersion\":1,\"threshold\":8}");
        jdbc.update("""
                insert into loyalty.account (id, organization_id, membership_id, asset_type, balance, version)
                values (?, ?, ?, 'STAMPS', 6, 2)
                """, STAMP_ACCOUNT, organizationId, membershipId);
        jdbc.update("""
                insert into loyalty.account (id, organization_id, membership_id, asset_type, balance, version)
                values (?, ?, ?, 'POINTS', 15, 1)
                """, POINTS_ACCOUNT, organizationId, membershipId);
        UUID earnedCycle = UUID.randomUUID();
        UUID openCycle = UUID.randomUUID();
        UUID earnedOperation = UUID.randomUUID();
        UUID openOperation = UUID.randomUUID();
        jdbc.update("""
                insert into loyalty.operation (id, organization_id, membership_id, program_version_id, kind, status, committed_at)
                values (?, ?, ?, ?, 'PURCHASE', 'COMPLETED', clock_timestamp())
                """, earnedOperation, organizationId, membershipId, PROGRAM);
        jdbc.update("""
                insert into loyalty.operation (id, organization_id, membership_id, program_version_id, kind, status, committed_at)
                values (?, ?, ?, ?, 'PURCHASE', 'COMPLETED', clock_timestamp())
                """, openOperation, organizationId, membershipId, PROGRAM);
        jdbc.update("""
                insert into loyalty.stamp_cycle
                    (id, organization_id, account_id, membership_id, program_version_id, ordinal, threshold, progress, status)
                values (?, ?, ?, ?, ?, 1, 8, 8, 'COMPLETED')
                """, earnedCycle, organizationId, STAMP_ACCOUNT, membershipId, PROGRAM);
        jdbc.update("""
                insert into loyalty.stamp_cycle
                    (id, organization_id, account_id, membership_id, program_version_id, ordinal, threshold, progress, status)
                values (?, ?, ?, ?, ?, 2, 8, 6, 'OPEN')
                """, openCycle, organizationId, STAMP_ACCOUNT, membershipId, PROGRAM);
        jdbc.update("""
                insert into loyalty.reward
                    (organization_id, account_id, membership_id, stamp_cycle_id, issued_operation_id, status)
                values (?, ?, ?, ?, ?, 'AVAILABLE')
                """, organizationId, STAMP_ACCOUNT, membershipId, earnedCycle, earnedOperation);
        log.info("Local demo loyalty card is ready");
    }
}
