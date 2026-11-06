package dev.loyalty.platform.webcard;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.jdbc.core.JdbcTemplate;

public final class WebCardSeed {

    public static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    static final String POINTS_RULES = "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":30}";
    static final String STAMP_RULES = "{\"rulesSchemaVersion\":1,\"threshold\":8}";

    private final JdbcTemplate jdbc;

    WebCardSeed(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Shop shop(UUID organizationId, UUID membershipId, String displayName) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "w" + suffix, PASSWORD_HASH);
        UUID organization = jdbc.queryForObject("""
                insert into organizations.organization
                    (id, inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values (?, '7700000000', 'Legal', ?, 'Contact', ?, 'Europe/Moscow', ?)
                returning id
                """, UUID.class, organizationId, displayName, suffix + "@example.invalid", staff);
        jdbc.update("""
                update organizations.organization
                set approval_status = 'APPROVED', approved_by = ?, approved_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, staff, organization);
        UUID location = jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Shop', 'Street 1', 'ACTIVE')
                returning id
                """, UUID.class, organization);
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at,
                     display_name, status)
                values (?, ?, 1, clock_timestamp(), 'СекретноеИмяКлиента', 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
        UUID membership = jdbc.queryForObject("""
                insert into customers.membership (id, organization_id, customer_id, state)
                values (?, ?, ?, 'ACTIVE')
                returning id
                """, UUID.class, membershipId, organization, customer);
        return new Shop(organization, staff, customer, membership, location, suffix + "@example.invalid");
    }

    UUID program(Shop shop, String type, String rules) {
        return jdbc.queryForObject("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 1, ?, cast(? as jsonb))
                returning id
                """, UUID.class, shop.organizationId(), type, rules);
    }

    UUID account(Shop shop, String assetType, long balance) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type, balance, version)
                values (?, ?, ?, ?, 3)
                returning id
                """, UUID.class, shop.organizationId(), shop.membershipId(), assetType, balance);
    }

    UUID operation(Shop shop) {
        return jdbc.queryForObject("""
                insert into loyalty.operation (organization_id, membership_id, kind, status, committed_at)
                values (?, ?, 'PURCHASE', 'COMPLETED', clock_timestamp())
                returning id
                """, UUID.class, shop.organizationId(), shop.membershipId());
    }

    void pointsLot(Shop shop, UUID accountId, UUID operationId, long remaining) {
        jdbc.update("""
                insert into loyalty.points_lot
                    (organization_id, account_id, membership_id, origin_operation_id,
                     original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, ?, ?, clock_timestamp() + interval '30 days', 'ACTIVE')
                """, shop.organizationId(), accountId, shop.membershipId(), operationId, remaining, remaining);
    }

    UUID cycle(Shop shop, UUID accountId, UUID programId, int threshold, long progress) {
        return jdbc.queryForObject("""
                insert into loyalty.stamp_cycle
                    (organization_id, account_id, membership_id, program_version_id,
                     ordinal, threshold, progress, status)
                values (?, ?, ?, ?, 1, ?, ?, 'OPEN')
                returning id
                """, UUID.class, shop.organizationId(), accountId, shop.membershipId(), programId, threshold, progress);
    }

    void reward(Shop shop, UUID accountId, UUID cycleId, UUID operationId, String status) {
        jdbc.update("""
                insert into loyalty.reward
                    (organization_id, account_id, membership_id, stamp_cycle_id, issued_operation_id, status)
                values (?, ?, ?, ?, ?, ?)
                """, shop.organizationId(), accountId, shop.membershipId(), cycleId, operationId, status);
    }

    void freeze(Shop shop) {
        jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'CUSTOMER_REQUEST',
                    version = version + 1
                where id = ?
                """, shop.membershipId());
    }

    void suspend(Shop shop) {
        jdbc.update("""
                update organizations.organization
                set approval_status = 'SUSPENDED', updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, shop.organizationId());
    }

    void anonymize(Shop shop) {
        jdbc.update("""
                update customers.customer
                set status = 'ANONYMIZED',
                    phone_lookup_hmac = null,
                    phone_ciphertext = null,
                    phone_crypto_key_version = null,
                    phone_verified_at = null,
                    display_name = null,
                    updated_at = clock_timestamp()
                where id = ?
                """, shop.customerId());
    }

    Effects effects() {
        return new Effects(
                count("loyalty.operation"),
                count("loyalty.ledger_entry"),
                count("loyalty.points_lot"),
                count("loyalty.stamp_cycle"),
                count("loyalty.reward"),
                count("infrastructure.outbox_event"),
                count("loyalty.account"));
    }

    void clear() {
        jdbc.update("""
                truncate table
                    loyalty.purchase_authorization,
                    loyalty.manual_purchase_policy,
                    infrastructure.outbox_event,
                    loyalty.ledger_entry,
                    loyalty.reward,
                    loyalty.stamp_cycle,
                    loyalty.points_lot,
                    loyalty.operation,
                    loyalty.account,
                    loyalty.program_version,
                    customers.customer_qr_presentation,
                    customers.recovery_attempt,
                    customers.customer_security_event,
                    customers.recovery_code,
                    customers.trusted_device_grant,
                    customers.customer_session,
                    customers.registration_consent,
                    customers.unverified_contact_claim,
                    customers.organization_enrollment,
                    identity.member_context,
                    identity.credential_challenge,
                    identity.membership_credential,
                    customers.membership,
                    customers.customer,
                    organizations.location_assignment,
                    organizations.invitation,
                    organizations.location,
                    organizations.staff_role,
                    organizations.organization,
                    identity.admin_grant,
                    identity.staff_browser_session,
                    identity.staff_session,
                    identity.platform_role,
                    identity.mfa_totp,
                    identity.staff_user
                cascade
                """);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    public record Shop(
            UUID organizationId,
            UUID staffId,
            UUID customerId,
            UUID membershipId,
            UUID locationId,
            String contactEmail) {
    }

    public record Effects(int operation, int ledger, int lot, int cycle, int reward, int outbox, int account) {
    }
}
