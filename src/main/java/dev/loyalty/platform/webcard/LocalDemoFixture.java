package dev.loyalty.platform.webcard;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The only membership a local demo may open. YAML ids are not proof of membership;
 * the row must be the fixture this class inserts.
 */
public final class LocalDemoFixture {

    static final UUID ORGANIZATION_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    static final UUID MEMBERSHIP_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    static final UUID CUSTOMER_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    static final String CONTACT_EMAIL = "demo-card@example.invalid";

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final UUID STAFF = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID PROGRAM = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID STAMP_ACCOUNT = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final UUID POINTS_ACCOUNT = UUID.fromString("77777777-7777-4777-8777-777777777777");

    private LocalDemoFixture() {
    }

    public static boolean isCanonical(UUID organizationId, UUID membershipId) {
        return ORGANIZATION_ID.equals(organizationId) && MEMBERSHIP_ID.equals(membershipId);
    }

    static boolean confirmed(JdbcTemplate jdbc) {
        Integer count = jdbc.queryForObject("""
                select count(*)
                from customers.membership m
                join organizations.organization o on o.id = m.organization_id
                join customers.customer c on c.id = m.customer_id
                where m.id = ?
                  and o.id = ?
                  and c.id = ?
                  and o.contact_email = ?
                  and o.approval_status = 'APPROVED'
                  and c.status = 'ACTIVE'
                  and m.state = 'ACTIVE'
                """, Integer.class, MEMBERSHIP_ID, ORGANIZATION_ID, CUSTOMER_ID, CONTACT_EMAIL);
        return count != null && count == 1;
    }

    static void insertIfAbsent(JdbcTemplate jdbc) {
        Integer existing = jdbc.queryForObject(
                "select count(*) from organizations.organization where id = ?", Integer.class, ORGANIZATION_ID);
        if (existing != null && existing > 0) {
            ensureEnrollment(jdbc);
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
                        ?, 'Europe/Moscow', ?, 'APPROVED', ?, clock_timestamp())
                """, ORGANIZATION_ID, CONTACT_EMAIL, STAFF, STAFF);
        jdbc.update("""
                insert into customers.customer
                    (id, phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, ?, 1, clock_timestamp(), 'ACTIVE')
                """, CUSTOMER_ID, hmac, cipher);
        jdbc.update("""
                insert into customers.membership (id, organization_id, customer_id, state)
                values (?, ?, ?, 'ACTIVE')
                """, MEMBERSHIP_ID, ORGANIZATION_ID, CUSTOMER_ID);
        jdbc.update("""
                insert into loyalty.program_version (id, organization_id, version_number, program_type, rules)
                values (?, ?, 1, 'STAMPS', cast(? as jsonb))
                """, PROGRAM, ORGANIZATION_ID, "{\"rulesSchemaVersion\":1,\"threshold\":8}");
        jdbc.update("""
                insert into loyalty.account (id, organization_id, membership_id, asset_type, balance, version)
                values (?, ?, ?, 'STAMPS', 6, 2)
                """, STAMP_ACCOUNT, ORGANIZATION_ID, MEMBERSHIP_ID);
        jdbc.update("""
                insert into loyalty.account (id, organization_id, membership_id, asset_type, balance, version)
                values (?, ?, ?, 'POINTS', 15, 1)
                """, POINTS_ACCOUNT, ORGANIZATION_ID, MEMBERSHIP_ID);
        UUID earnedCycle = UUID.randomUUID();
        UUID openCycle = UUID.randomUUID();
        UUID earnedOperation = UUID.randomUUID();
        UUID openOperation = UUID.randomUUID();
        jdbc.update("""
                insert into loyalty.operation (id, organization_id, membership_id, program_version_id, kind, status, committed_at)
                values (?, ?, ?, ?, 'PURCHASE', 'COMPLETED', clock_timestamp())
                """, earnedOperation, ORGANIZATION_ID, MEMBERSHIP_ID, PROGRAM);
        jdbc.update("""
                insert into loyalty.operation (id, organization_id, membership_id, program_version_id, kind, status, committed_at)
                values (?, ?, ?, ?, 'PURCHASE', 'COMPLETED', clock_timestamp())
                """, openOperation, ORGANIZATION_ID, MEMBERSHIP_ID, PROGRAM);
        jdbc.update("""
                insert into loyalty.stamp_cycle
                    (id, organization_id, account_id, membership_id, program_version_id, ordinal, threshold, progress, status)
                values (?, ?, ?, ?, ?, 1, 8, 8, 'COMPLETED')
                """, earnedCycle, ORGANIZATION_ID, STAMP_ACCOUNT, MEMBERSHIP_ID, PROGRAM);
        jdbc.update("""
                insert into loyalty.stamp_cycle
                    (id, organization_id, account_id, membership_id, program_version_id, ordinal, threshold, progress, status)
                values (?, ?, ?, ?, ?, 2, 8, 6, 'OPEN')
                """, openCycle, ORGANIZATION_ID, STAMP_ACCOUNT, MEMBERSHIP_ID, PROGRAM);
        jdbc.update("""
                insert into loyalty.reward
                    (organization_id, account_id, membership_id, stamp_cycle_id, issued_operation_id, status)
                values (?, ?, ?, ?, ?, 'AVAILABLE')
                """, ORGANIZATION_ID, STAMP_ACCOUNT, MEMBERSHIP_ID, earnedCycle, earnedOperation);
        ensureEnrollment(jdbc);
    }

    private static void ensureEnrollment(JdbcTemplate jdbc) {
        dev.loyalty.platform.customer.EnrollmentCodes.ensure(
                jdbc, ORGANIZATION_ID, "c0ffee11111111111111111111111111");
    }
}
