package dev.loyalty.platform.pr002;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.flywaydb.core.Flyway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaStructureIT extends Pr002ApiTest {

    @Autowired
    Flyway flyway;

    @Test
    void db01AndDb08FlywayAppliesV1ThenV2WithoutRewritingV1() throws Exception {
        Integer history = jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class);
        Integer success = jdbc.queryForObject("select count(*) from flyway_schema_history where success", Integer.class);
        assertThat(history).isEqualTo(10);
        assertThat(success).isEqualTo(10);
        assertThat(jdbc.queryForList("select version from flyway_schema_history order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        flyway.migrate();
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class)).isEqualTo(10);

        String v1 = Files.readString(Path.of("src/main/resources/db/migration/V1__bootstrap.sql"));
        assertThat(v1).contains("CREATE SCHEMA IF NOT EXISTS infrastructure");
        assertThat(v1).doesNotContain("staff_user");
        assertThat(Files.list(Path.of("src/main/resources/db/migration"))
                .map(path -> path.getFileName().toString())
                .toList()).containsExactlyInAnyOrder(
                        "V1__bootstrap.sql",
                        "V2__identity_organizations_customers.sql",
                        "V3__infrastructure_outbox.sql",
                        "V4__loyalty_engine.sql",
                        "V5__identity_membership_security.sql",
                        "V6__customer_registration_session.sql",
                        "V7__customer_qr_presentation.sql",
                        "V8__staff_browser_session.sql",
                        "V9__manual_purchase_authorization.sql",
                        "V10__purchase_authorization_binding.sql");
    }

    @Test
    void db02CreatesExactlyThePlannedTables() {
        assertThat(jdbc.queryForList("""
                select table_schema || '.' || table_name
                from information_schema.tables
                where table_schema in ('identity', 'organizations', 'customers', 'infrastructure')
                  and table_type = 'BASE TABLE'
                order by 1
                """, String.class)).containsExactly(
                "customers.customer",
                "customers.customer_qr_presentation",
                "customers.customer_security_event",
                "customers.customer_session",
                "customers.membership",
                "customers.organization_enrollment",
                "customers.recovery_attempt",
                "customers.recovery_code",
                "customers.registration_consent",
                "customers.trusted_device_grant",
                "customers.unverified_contact_claim",
                "identity.admin_grant",
                "identity.credential_challenge",
                "identity.member_context",
                "identity.membership_credential",
                "identity.mfa_totp",
                "identity.platform_role",
                "identity.staff_browser_session",
                "identity.staff_session",
                "identity.staff_user",
                "infrastructure.audit_event",
                "infrastructure.outbox_event",
                "organizations.invitation",
                "organizations.location",
                "organizations.location_assignment",
                "organizations.organization",
                "organizations.staff_role");
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.schemata
                where schema_name in ('billing', 'wallet')
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForList("""
                select table_name from information_schema.tables
                where table_schema = 'loyalty' and table_type = 'BASE TABLE'
                order by 1
                """, String.class)).containsExactly(
                "account", "ledger_entry", "manual_purchase_policy", "operation", "points_lot",
                "program_version", "purchase_authorization", "reward", "stamp_cycle");
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.tables where table_name = 'outbox_event'
                """, Integer.class)).isEqualTo(1);
    }

    @Test
    void db03AllowsDuplicateInnAndDb04RejectsCrossOrganizationAssignment() {
        UUID user = insertStaff("db03" + UUID.randomUUID().toString().substring(0, 8));
        UUID first = insertOrganization(user, VALID_INN);
        UUID second = insertOrganization(user, VALID_INN);
        assertThat(first).isNotEqualTo(second);
        UUID foreignLocation = insertLocation(second);
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, first, user);
        assertThatThrownBy(() -> jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, first, user, foreignLocation))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("""
                select count(*) from organizations.location_assignment
                where organization_id = ? and location_id = ?
                """, Integer.class, first, foreignLocation)).isZero();
    }

    @Test
    void db05AndDb06EnforceMembershipAndPhoneUniqueness() {
        UUID user = insertStaff("db05" + UUID.randomUUID().toString().substring(0, 8));
        UUID firstOrg = insertOrganization(user, VALID_INN);
        UUID secondOrg = insertOrganization(user, VALID_INN_12);
        UUID customer = insertCustomer();
        jdbc.update("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                """, firstOrg, customer);
        assertThatThrownBy(() -> jdbc.update("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                """, firstOrg, customer)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        jdbc.update("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                """, secondOrg, customer);
        assertThat(jdbc.queryForObject("select count(*) from customers.membership where customer_id = ?", Integer.class, customer))
                .isEqualTo(2);

        byte[] hmac = new byte[32];
        java.util.Arrays.fill(hmac, (byte) 7);
        insertCustomerWithPhone(hmac);
        assertThatThrownBy(() -> insertCustomerWithPhone(hmac))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        jdbc.update("""
                insert into customers.customer (status) values ('ANONYMIZED')
                """);
        jdbc.update("""
                insert into customers.customer (status) values ('ANONYMIZED')
                """);
    }

    @Test
    void db07AuditIsAppendOnly() {
        UUID id = jdbc.queryForObject("""
                insert into infrastructure.audit_event (action, target_type, correlation_id)
                values ('STAFF_REGISTERED', 'STAFF_USER', gen_random_uuid())
                returning id
                """, UUID.class);
        assertThatThrownBy(() -> jdbc.update("update infrastructure.audit_event set action = 'CHANGED' where id = ?", id))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("delete from infrastructure.audit_event where id = ?", id))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("select action from infrastructure.audit_event where id = ?", String.class, id))
                .isEqualTo("STAFF_REGISTERED");
    }

    private UUID insertStaff(String username) {
        return jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, '$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa')
                returning id
                """, UUID.class, username);
    }

    private UUID insertOrganization(UUID user, String inn) {
        return jdbc.queryForObject("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values (?, 'Legal', 'Display', 'Contact', 'a@b.test', 'Europe/Moscow', ?)
                returning id
                """, UUID.class, inn, user);
    }

    private UUID insertLocation(UUID organizationId) {
        return jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text)
                values (?, 'Shop', 'Street 1')
                returning id
                """, UUID.class, organizationId);
    }

    private UUID insertCustomer() {
        byte[] hmac = UUID.randomUUID().toString().repeat(2).substring(0, 32).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return insertCustomerWithPhone(hmac);
    }

    private UUID insertCustomerWithPhone(byte[] hmac) {
        byte[] cipher = new byte[29];
        java.util.Arrays.fill(cipher, (byte) 3);
        return jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
    }
}
