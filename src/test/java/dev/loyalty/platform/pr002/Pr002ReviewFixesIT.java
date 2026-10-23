package dev.loyalty.platform.pr002;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import dev.loyalty.platform.identity.domain.OpaqueTokens;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

import static org.assertj.core.api.Assertions.assertThat;

class Pr002ReviewFixesIT extends Pr002ApiTest {

    @Autowired
    DataSource dataSource;

    @Autowired
    ApplicationContext applicationContext;

    @Test
    void suspendedOrganizationRejectsGrantAndAdministrativeMutations() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID locationId = location(organizationId, admin.accessToken(), grant, "Open");
        StaffSession barista = registerAndLogin();
        acceptBarista(organizationId, locationId, admin.accessToken(), grant, barista);
        int archived = auditCount(organizationId, "LOCATION_ARCHIVED");
        assertThat(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive",
                null, admin.accessToken(), grant).status()).isEqualTo(200);
        assertThat(auditCount(organizationId, "LOCATION_ARCHIVED")).isEqualTo(archived + 1);
        assertThat(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive",
                null, admin.accessToken(), grant).status()).isEqualTo(200);
        assertThat(auditCount(organizationId, "LOCATION_ARCHIVED")).isEqualTo(archived + 1);
        assertThat(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/restore",
                null, admin.accessToken(), grant).status()).isEqualTo(200);
        int restored = auditCount(organizationId, "LOCATION_RESTORED");
        assertThat(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/restore",
                null, admin.accessToken(), grant).status()).isEqualTo(200);
        assertThat(auditCount(organizationId, "LOCATION_RESTORED")).isEqualTo(restored);

        exchange(HttpMethod.DELETE, assignment(organizationId, barista.staffUserId(), locationId), null, admin.accessToken(), grant);
        int deactivated = auditCount(organizationId, "ASSIGNMENT_DEACTIVATED");
        exchange(HttpMethod.DELETE, assignment(organizationId, barista.staffUserId(), locationId), null, admin.accessToken(), grant);
        assertThat(auditCount(organizationId, "ASSIGNMENT_DEACTIVATED")).isEqualTo(deactivated);
        exchange(HttpMethod.PUT, assignment(organizationId, barista.staffUserId(), locationId), null, admin.accessToken(), grant);
        int added = auditCount(organizationId, "ASSIGNMENT_ADDED");
        exchange(HttpMethod.PUT, assignment(organizationId, barista.staffUserId(), locationId), null, admin.accessToken(), grant);
        assertThat(auditCount(organizationId, "ASSIGNMENT_ADDED")).isEqualTo(added);

        var auditRows = jdbc.queryForList("""
                select actor_user_id, organization_id, target_id, action, metadata->>'staffUserId' as staff_user_id, occurred_at
                from infrastructure.audit_event
                where organization_id = ? and action = 'ASSIGNMENT_ADDED' and target_id = ?
                """, organizationId, locationId);
        assertThat(auditRows).isNotEmpty().allSatisfy(auditRow -> {
            assertThat(auditRow.get("organization_id")).isEqualTo(organizationId);
            assertThat(auditRow.get("target_id")).isEqualTo(locationId);
            assertThat(auditRow.get("staff_user_id")).isEqualTo(barista.staffUserId().toString());
            assertThat(auditRow.get("action")).isEqualTo("ASSIGNMENT_ADDED");
            assertThat(auditRow.get("actor_user_id")).isNotNull();
            assertThat(auditRow.get("occurred_at")).isNotNull();
        });
        assertThat(auditRows).anySatisfy(auditRow -> assertThat(auditRow.get("actor_user_id")).isEqualTo(admin.staffUserId()));
        assertThat(jdbc.queryForList("""
                select metadata::text as metadata from infrastructure.audit_event
                where organization_id = ? and action = 'ASSIGNMENT_ADDED' and target_id = ?
                """, organizationId, locationId)).allSatisfy(row ->
                assertThat(String.valueOf(row.get("metadata"))).doesNotContain("@").doesNotContain("phone"));

        suspend(organizationId);
        int grants = grantCount(organizationId);
        int locations = locationCount(organizationId);
        long version = version(organizationId);
        ApiResponse renewed = post("/v1/staff/mfa/admin-grants",
                "{\"scopeType\":\"ORGANIZATION\",\"organizationId\":\"" + organizationId + "\",\"code\":\"000000\"}",
                admin.accessToken(), null);
        assertThat(renewed.status()).isEqualTo(403);
        assertThat(renewed.body()).contains("ORGANIZATION_SUSPENDED");
        assertThat(grantCount(organizationId)).isEqualTo(grants);

        assertRejected(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Blocked\",\"addressText\":\"Street 9\"}", admin.accessToken(), grant));
        assertRejected(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive",
                null, admin.accessToken(), grant));
        assertRejected(post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/restore",
                null, admin.accessToken(), grant));
        assertRejected(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", admin.accessToken(), grant));
        assertRejected(post("/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/roles/BARISTA/revoke",
                null, admin.accessToken(), grant));
        assertRejected(exchange(HttpMethod.PUT, assignment(organizationId, barista.staffUserId(), locationId),
                null, admin.accessToken(), grant));
        assertRejected(exchange(HttpMethod.DELETE, assignment(organizationId, barista.staffUserId(), locationId),
                null, admin.accessToken(), grant));

        assertThat(locationCount(organizationId)).isEqualTo(locations);
        assertThat(version(organizationId)).isEqualTo(version);
        assertThat(jdbc.queryForObject("select lifecycle_status from organizations.location where id = ?", String.class, locationId))
                .isEqualTo("NEW");
        assertThat(jdbc.queryForObject("""
                select status from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, String.class, organizationId, barista.staffUserId())).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("""
                select status from organizations.location_assignment
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, String.class, organizationId, barista.staffUserId(), locationId)).isEqualTo("ACTIVE");
        ApiResponse readable = exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, admin.accessToken(), null);
        assertThat(readable.status()).isEqualTo(200);
        assertThat(readable.body()).contains("SUSPENDED");
    }

    @Test
    void submittedOrganizationKeepsItsGrantAndPlatformAdminIsNotBlocked() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID submitted = apply(admin.accessToken());
        String grant = organizationGrant(admin.accessToken(), submitted);
        assertThat(grant).isNotBlank();
        ApiResponse location = post("/v1/organizations/" + submitted + "/locations",
                "{\"name\":\"Draft\",\"addressText\":\"Street 1\"}", admin.accessToken(), grant);
        assertThat(location.status()).isEqualTo(403);
        assertThat(location.body()).contains("ORGANIZATION_NOT_APPROVED");
        assertThat(locationCount(submitted)).isZero();

        UUID suspended = apply(admin.accessToken(), VALID_INN_12);
        approve(suspended);
        suspend(suspended);
        StaffSession platform = registerAndLogin();
        confirmTotp(platform.accessToken());
        jdbc.update("insert into identity.platform_role (staff_user_id) values (?)", platform.staffUserId());
        String platformGrant = platformGrant(platform.accessToken());
        ApiResponse blockedDecision = post("/v1/platform/organizations/" + suspended + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"again\"}", platform.accessToken(), platformGrant);
        assertThat(blockedDecision.status()).isEqualTo(409);
        assertThat(blockedDecision.body()).contains("STATE_CONFLICT").doesNotContain("ORGANIZATION_SUSPENDED");
        ApiResponse approved = post("/v1/platform/organizations/" + submitted + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", platform.accessToken(), platformGrant(platform.accessToken(), 1));
        assertThat(approved.status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select approval_status from organizations.organization where id = ?", String.class, submitted))
                .isEqualTo("APPROVED");
    }

    @Test
    void concurrentSuspensionWinsBeforeTheAdministrativeCommand() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID locationId = location(organizationId, admin.accessToken(), grant, "Race");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection.prepareStatement(
                    "select id from organizations.organization where id = ? for update")) {
                lock.setObject(1, organizationId);
                try (var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<ApiResponse> archive = executor.submit(() -> post(
                        "/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive",
                        null, admin.accessToken(), grant));
                try (PreparedStatement update = connection.prepareStatement(
                        "update organizations.organization set approval_status = 'SUSPENDED', updated_at = clock_timestamp() where id = ?")) {
                    update.setObject(1, organizationId);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                connection.commit();
                ApiResponse response = archive.get(15, TimeUnit.SECONDS);
                assertThat(response.status()).isEqualTo(403);
                assertThat(response.body()).contains("ORGANIZATION_SUSPENDED");
            } finally {
                executor.shutdownNow();
            }
        }
        assertThat(jdbc.queryForObject("select lifecycle_status from organizations.location where id = ?", String.class, locationId))
                .isEqualTo("NEW");
        assertThat(auditCount(organizationId, "LOCATION_ARCHIVED")).isZero();
    }

    @Test
    void passwordsAtAndBeyondTheBcryptLimitAuthenticate() throws Exception {
        assertRegistered("ascii72", "a".repeat(72));
        assertRegistered("ascii73", "b".repeat(73));
        assertRegistered("ascii128", "c".repeat(128));
        assertRegistered("cyr36", "я".repeat(36));
        assertRegistered("cyr37", "ю".repeat(37));

        String shared = "d".repeat(72);
        String left = shared + "LEFT-tail-value";
        String right = shared + "RIGHT-tail-value";
        String leftUser = user("left");
        String rightUser = user("right");
        assertThat(post("/v1/staff/accounts", credentials(leftUser, left), null, null).status()).isEqualTo(201);
        assertThat(post("/v1/staff/accounts", credentials(rightUser, right), null, null).status()).isEqualTo(201);
        assertThat(post("/v1/staff/sessions", credentials(leftUser, left), null, null).status()).isEqualTo(200);
        assertThat(post("/v1/staff/sessions", credentials(leftUser, right), null, null).status()).isEqualTo(401);
        assertThat(post("/v1/staff/sessions", credentials(rightUser, left), null, null).status()).isEqualTo(401);

        assertThat(post("/v1/staff/accounts", credentials(user("short"), "short-pass"), null, null).status()).isEqualTo(422);
        assertThat(post("/v1/staff/accounts", credentials(user("long"), "e".repeat(129)), null, null).status()).isEqualTo(422);

        String legacyUser = user("legacy");
        String legacyPassword = "legacy-password-ok";
        assertThat(post("/v1/staff/accounts", credentials(legacyUser, legacyPassword), null, null).status()).isEqualTo(201);
        String legacyHash = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12).encode(legacyPassword);
        jdbc.update("update identity.staff_user set password_hash = ? where username_normalized = ?", legacyHash, legacyUser);
        assertThat(post("/v1/staff/sessions", credentials(legacyUser, legacyPassword), null, null).status()).isEqualTo(200);
        assertThat(post("/v1/staff/sessions", credentials(legacyUser, legacyPassword + "x"), null, null).status()).isEqualTo(401);
    }

    @Test
    void grantExpirySessionBindingLogoutAndTenantBoundariesHold() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID ownLocation = location(organizationId, admin.accessToken(), grant, "Own");

        StaffSession both = registerAndLogin();
        acceptAdmin(organizationId, admin.accessToken(), grant, both);
        confirmTotp(both.accessToken());
        acceptBarista(organizationId, ownLocation, admin.accessToken(), grant, both);
        assertThat(jdbc.queryForObject("""
                select count(*) from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and status = 'ACTIVE'
                """, Integer.class, organizationId, both.staffUserId())).isEqualTo(2);
        assertThat(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"No grant\",\"addressText\":\"Street 2\"}", both.accessToken(), null).status()).isEqualTo(403);
        String bothGrant = organizationGrant(both.accessToken(), organizationId);
        assertThat(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"With grant\",\"addressText\":\"Street 3\"}", both.accessToken(), bothGrant).status()).isEqualTo(201);

        UUID other = apply(registerAndLogin().accessToken(), VALID_INN_12);
        approve(other);
        StaffSession otherAdmin = registerAndLogin();
        confirmTotp(otherAdmin.accessToken());
        UUID outsiderOrg = apply(otherAdmin.accessToken());
        approve(outsiderOrg);
        String outsiderGrant = organizationGrant(otherAdmin.accessToken(), outsiderOrg);
        UUID foreignLocation = location(outsiderOrg, otherAdmin.accessToken(), outsiderGrant, "Foreign");
        int invitations = jdbc.queryForObject("select count(*) from organizations.invitation where location_id = ?", Integer.class, foreignLocation);
        ApiResponse foreignInvite = post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + foreignLocation + "\"}", admin.accessToken(), grant);
        assertThat(foreignInvite.status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(*) from organizations.invitation where location_id = ?", Integer.class, foreignLocation))
                .isEqualTo(invitations);
        ApiResponse foreignAssign = exchange(HttpMethod.PUT, assignment(organizationId, both.staffUserId(), foreignLocation),
                null, admin.accessToken(), grant);
        assertThat(foreignAssign.status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("""
                select count(*) from organizations.location_assignment
                where organization_id = ? and location_id = ?
                """, Integer.class, organizationId, foreignLocation)).isZero();
        assertThat(exchange(HttpMethod.GET, "/v1/organizations/" + outsiderOrg, null, admin.accessToken(), null).status()).isEqualTo(404);
        assertThat(post("/v1/organizations/" + other + "/locations",
                "{\"name\":\"Cross\",\"addressText\":\"Street 4\"}", admin.accessToken(), grant).status()).isEqualTo(404);
        assertThat(locationCount(other)).isZero();

        ApiResponse secondLogin = post("/v1/staff/sessions", credentials(admin.username()), null, null);
        String secondToken = json.readTree(secondLogin.body()).get("accessToken").asText();
        int beforeForeignSession = locationCount(organizationId);
        ApiResponse foreignSession = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Other session\",\"addressText\":\"Street 5\"}", secondToken, grant);
        assertThat(foreignSession.status()).isEqualTo(403);
        assertThat(foreignSession.body()).contains("MFA_REQUIRED");
        assertThat(locationCount(organizationId)).isEqualTo(beforeForeignSession);

        jdbc.update("""
                update identity.admin_grant
                set created_at = base.created_at,
                    expires_at = base.created_at + interval '9 minutes'
                from (select clock_timestamp() - interval '12 minutes' as created_at) base
                where token_sha256 = ?
                """, dev.loyalty.platform.identity.domain.OpaqueTokens.sha256(grant).orElseThrow());
        int beforeExpired = locationCount(organizationId);
        ApiResponse expired = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Expired\",\"addressText\":\"Street 6\"}", admin.accessToken(), grant);
        assertThat(expired.status()).isEqualTo(403);
        assertThat(expired.body()).contains("MFA_REQUIRED");
        assertThat(locationCount(organizationId)).isEqualTo(beforeExpired);

        String freshGrant = organizationGrant(secondToken, organizationId, 1);
        ApiResponse otherSession = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Fresh grant\",\"addressText\":\"Street 7\"}", secondToken, freshGrant);
        assertThat(otherSession.status()).isEqualTo(201);
        assertThat(exchange(HttpMethod.DELETE, "/v1/staff/sessions/current", null, secondToken, null).status()).isEqualTo(204);
        ApiResponse afterLogout = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"After logout\",\"addressText\":\"Street 8\"}", secondToken, freshGrant);
        assertThat(afterLogout.status()).isEqualTo(401);

        jdbc.update("update identity.staff_user set status = 'DISABLED' where id = ?", admin.staffUserId());
        assertThat(exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, admin.accessToken(), null).status()).isEqualTo(401);

        StaffSession replacement = registerAndLogin();
        confirmTotp(replacement.accessToken());
        acceptAdmin(organizationId, both.accessToken(), bothGrant, replacement);
        String replacementGrant = organizationGrant(replacement.accessToken(), organizationId);
        assertThat(post("/v1/organizations/" + organizationId + "/staff/" + both.staffUserId() + "/roles/BARISTA/revoke",
                null, replacement.accessToken(), replacementGrant).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("""
                select status from organizations.location_assignment
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, String.class, organizationId, both.staffUserId(), ownLocation)).isEqualTo("INACTIVE");
        assertThat(jdbc.queryForObject("""
                select status from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, String.class, organizationId, both.staffUserId())).isEqualTo("REVOKED");
    }

    @Test
    void loginLockSurvivesUntilFifteenMinutesElapse() {
        String username = user("lock");
        assertThat(post("/v1/staff/accounts", credentials(username, PASSWORD), null, null).status()).isEqualTo(201);
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThat(post("/v1/staff/sessions", credentials(username, "wrong-password-value"), null, null).status()).isEqualTo(401);
        }
        ApiResponse locked = post("/v1/staff/sessions", credentials(username, "wrong-password-value"), null, null);
        assertThat(locked.status()).isEqualTo(429);
        Double remainingSeconds = jdbc.queryForObject("""
                select extract(epoch from (locked_until - clock_timestamp()))
                from identity.staff_user where username_normalized = ?
                """, Double.class, username);
        assertThat(remainingSeconds).isBetween(14 * 60d, 15 * 60d + 5);
        assertThat(post("/v1/staff/sessions", credentials(username, PASSWORD), null, null).status()).isEqualTo(429);
        jdbc.update("""
                update identity.staff_user
                set locked_until = clock_timestamp() - interval '1 second'
                where username_normalized = ?
                """, username);
        assertThat(post("/v1/staff/sessions", credentials(username, PASSWORD), null, null).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select failed_login_count from identity.staff_user where username_normalized = ?", Integer.class, username))
                .isZero();
    }

    @Test
    void invalidPathUuidIs400AndOtherFailuresKeepTheirStatus() throws Exception {
        StaffSession admin = registerAndLogin();
        ApiResponse organization = exchange(HttpMethod.GET, "/v1/organizations/not-a-uuid", null, admin.accessToken(), null);
        assertThat(organization.status()).isEqualTo(400);
        assertThat(organization.body()).contains("BAD_REQUEST").contains("traceId").doesNotContain("Exception");
        ApiResponse location = post("/v1/organizations/" + UUID.randomUUID() + "/locations/not-a-uuid/archive", null, admin.accessToken(), null);
        assertThat(location.status()).isEqualTo(400);
        ApiResponse staff = exchange(HttpMethod.PUT,
                "/v1/organizations/" + UUID.randomUUID() + "/staff/not-a-uuid/locations/" + UUID.randomUUID() + "/assignment",
                null, admin.accessToken(), null);
        assertThat(staff.status()).isEqualTo(400);
        assertThat(post("/v1/staff/accounts", "{", null, null).status()).isEqualTo(422);
        assertThat(exchange(HttpMethod.POST, "/v1/customers/register", "{}", admin.accessToken(), null).status()).isEqualTo(404);
    }

    @Test
    void springSecurityDoesNotGenerateAnInMemoryUser() {
        assertThat(GeneratedSecurityPasswordProbe.SEEN).isFalse();
        assertThat(applicationContext.getBeansOfType(InMemoryUserDetailsManager.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(UserDetailsService.class)).isEmpty();
        assertThat(post("/v1/staff/accounts", credentials(user("sec")), null, null).status()).isEqualTo(201);
    }

    @Test
    void passwordLengthIsMeasuredInUnicodeCodePointsOnTheHttpPath() throws Exception {
        assertRejectedPassword("😀".repeat(6));
        assertRejectedPassword("😀".repeat(11));
        assertRejectedPassword("😀".repeat(129));
        assertRejectedPassword("a".repeat(129));
        String surrogateUser = user("sur");
        ApiResponse surrogate = post("/v1/staff/accounts",
                "{\"username\":\"" + surrogateUser + "\",\"password\":\"01234567890\\uD800\"}", null, null);
        assertThat(surrogate.status()).isEqualTo(422);
        assertThat(surrogate.body()).contains("VALIDATION_ERROR");
        assertThat(jdbc.queryForObject(
                "select count(*) from identity.staff_user where username_normalized = ?", Integer.class, surrogateUser)).isZero();
        assertRegistered("emoji12", "😀".repeat(12));
        assertRegistered("emoji65", "😀".repeat(65));
        assertRegistered("emoji128", "😀".repeat(128));
        assertRegistered("ascii12", "a".repeat(12));
        assertRegistered("plain128", "b".repeat(128));
        assertRegistered("cyr37", "я".repeat(37));
        assertRegistered("mixed", "Abcдеж" + "😀".repeat(8));
    }

    @Test
    void organizationGrantIsBoundToItsOrganizationEvenWhenTheUserAdministersBoth() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationA = apply(admin.accessToken());
        UUID organizationB = apply(admin.accessToken(), VALID_INN_12);
        approve(organizationA);
        approve(organizationB);
        assertThat(activeAdmins(organizationA)).isEqualTo(1);
        assertThat(activeAdmins(organizationB)).isEqualTo(1);
        String grantA = organizationGrant(admin.accessToken(), organizationA);
        int createdInB = auditCount(organizationB, "LOCATION_CREATED");
        ApiResponse denied = post("/v1/organizations/" + organizationB + "/locations",
                "{\"name\":\"Wrong grant\",\"addressText\":\"Street 1\"}", admin.accessToken(), grantA);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.body()).contains("MFA_REQUIRED");
        assertThat(locationCount(organizationB)).isZero();
        assertThat(auditCount(organizationB, "LOCATION_CREATED")).isEqualTo(createdInB);

        String grantB = organizationGrant(admin.accessToken(), organizationB, 1);
        assertThat(post("/v1/organizations/" + organizationB + "/locations",
                "{\"name\":\"Right grant\",\"addressText\":\"Street 2\"}", admin.accessToken(), grantB).status()).isEqualTo(201);
        assertThat(locationCount(organizationB)).isEqualTo(1);

        int createdInA = auditCount(organizationA, "LOCATION_CREATED");
        ApiResponse reverse = post("/v1/organizations/" + organizationA + "/locations",
                "{\"name\":\"Reverse\",\"addressText\":\"Street 3\"}", admin.accessToken(), grantB);
        assertThat(reverse.status()).isEqualTo(403);
        assertThat(reverse.body()).contains("MFA_REQUIRED");
        assertThat(locationCount(organizationA)).isZero();
        assertThat(auditCount(organizationA, "LOCATION_CREATED")).isEqualTo(createdInA);
    }

    @Test
    void legacySixEmojiPasswordStillAuthenticatesWhileNewRegistrationRejectsIt() {
        String legacyPassword = "😀".repeat(6);
        String username = user("oldemoji");
        assertThat(post("/v1/staff/accounts", credentials(username, legacyPassword), null, null).status()).isEqualTo(422);
        String legacyHash = new BCryptPasswordEncoder(12).encode(legacyPassword);
        UUID staffUserId = jdbc.queryForObject(
                "insert into identity.staff_user (username_normalized, password_hash) values (?, ?) returning id",
                UUID.class, username, legacyHash);
        assertHashEquals(username, legacyHash);
        assertThat(liveSessions(staffUserId)).isZero();

        ApiResponse logged = post("/v1/staff/sessions", credentials(username, legacyPassword), null, null);
        assertThat(logged.status()).isEqualTo(200);
        assertThat(logged.body()).contains("accessToken").doesNotContain(legacyPassword);
        String accessToken = json.readTree(logged.body()).get("accessToken").asText();
        assertThat(accessToken).isNotBlank();
        assertHashEquals(username, legacyHash);

        ApiResponse enrolled = post("/v1/staff/mfa/totp/enroll", null, accessToken, null);
        assertThat(enrolled.status()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                "select count(*) from identity.mfa_totp where staff_user_id = ?",
                Integer.class, staffUserId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from identity.staff_session
                where staff_user_id = ?
                  and token_sha256 = ?
                  and revoked_at is null
                  and expires_at > clock_timestamp()
                """, Integer.class, staffUserId, OpaqueTokens.sha256(accessToken).orElseThrow())).isEqualTo(1);

        int sessionsAfterLogin = liveSessions(staffUserId);
        ApiResponse wrong = post("/v1/staff/sessions", credentials(username, "wrong-password-value"), null, null);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.body()).contains("INVALID_CREDENTIALS");
        assertThat(liveSessions(staffUserId)).isEqualTo(sessionsAfterLogin);
        assertHashEquals(username, legacyHash);
        assertThat(post("/v1/staff/sessions", credentials(username, ""), null, null).status()).isEqualTo(422);
        assertThat(post("/v1/staff/sessions", credentials(username, "a".repeat(4097)), null, null).status()).isEqualTo(422);

        String versioned = user("v1hash");
        assertThat(post("/v1/staff/accounts", credentials(versioned, "a".repeat(12)), null, null).status()).isEqualTo(201);
        assertThat(post("/v1/staff/sessions", credentials(versioned, "a".repeat(12)), null, null).status()).isEqualTo(200);

        String unknown = user("badver");
        jdbc.update("insert into identity.staff_user (username_normalized, password_hash) values (?, ?)",
                unknown, "{bcrypt-sha256-v2}" + "a".repeat(40));
        ApiResponse rejected = post("/v1/staff/sessions", credentials(unknown, "a".repeat(12)), null, null);
        assertThat(rejected.status()).isEqualTo(401);
        assertThat(rejected.body()).contains("INVALID_CREDENTIALS");
    }

    @RepeatedTest(5)
    void concurrentSelfRevokeLeavesExactlyOneAdministrator() throws Exception {
        StaffSession first = registerAndLogin();
        confirmTotp(first.accessToken());
        UUID organizationId = apply(first.accessToken());
        approve(organizationId);
        String firstGrant = organizationGrant(first.accessToken(), organizationId);
        StaffSession second = registerAndLogin();
        acceptAdmin(organizationId, first.accessToken(), firstGrant, second);
        confirmTotp(second.accessToken());
        String secondGrant = organizationGrant(second.accessToken(), organizationId);
        assertThat(activeAdmins(organizationId)).isEqualTo(2);
        int revokedBefore = auditCount(organizationId, "ROLE_REVOKED");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        boolean released = false;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement(
                        "select id from organizations.organization where id = ? for update")) {
                    lock.setObject(1, organizationId);
                    try (ResultSet rows = lock.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                }
                int holderPid;
                try (PreparedStatement pid = connection.prepareStatement("select pg_backend_pid()")) {
                    try (ResultSet rows = pid.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        holderPid = rows.getInt(1);
                    }
                }
                Future<ApiResponse> left = executor.submit(() -> post(
                        "/v1/organizations/" + organizationId + "/staff/" + first.staffUserId() + "/roles/ADMIN/revoke",
                        null, first.accessToken(), firstGrant));
                Future<ApiResponse> right = executor.submit(() -> post(
                        "/v1/organizations/" + organizationId + "/staff/" + second.staffUserId() + "/roles/ADMIN/revoke",
                        null, second.accessToken(), secondGrant));
                Set<Integer> waiters = awaitRaceWaiters(holderPid);
                connection.commit();
                released = true;
                ApiResponse firstResponse = left.get(20, TimeUnit.SECONDS);
                ApiResponse secondResponse = right.get(20, TimeUnit.SECONDS);
                int admins = activeAdmins(organizationId);
                int revoked = auditCount(organizationId, "ROLE_REVOKED") - revokedBefore;
                recordRace(holderPid, waiters, firstResponse.status(), secondResponse.status(), admins, revoked);
                ApiResponse succeeded = firstResponse.status() == 204 ? firstResponse : secondResponse;
                ApiResponse rejected = firstResponse.status() == 204 ? secondResponse : firstResponse;
                assertThat(succeeded.status()).isEqualTo(204);
                assertThat(rejected.status()).isEqualTo(409);
                assertThat(rejected.body()).contains("LAST_ADMIN_REQUIRED");
                assertThat(firstResponse.status()).isNotEqualTo(500);
                assertThat(secondResponse.status()).isNotEqualTo(500);
                assertThat(admins).isEqualTo(1);
                assertThat(revoked).isEqualTo(1);
            } finally {
                if (!released) {
                    connection.rollback();
                }
            }
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    private Set<Integer> awaitRaceWaiters(int holderPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        ObservedLocks last = ObservedLocks.empty();
        while (System.nanoTime() < deadline) {
            last = observeLocks(holderPid);
            if (last.confirmed()) {
                return last.chain();
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Expected two organization-lock backends transitively blocked by pid " + holderPid
                + " but chain=" + last.chain() + " organizationStatements=" + last.organizationStatements()
                + ". Activity: " + jdbc.queryForList("""
                select pid, state, wait_event_type, wait_event, pg_blocking_pids(pid) as blocking, left(query, 160) as query
                from pg_stat_activity where datname = current_database()
                """));
    }

    private ObservedLocks observeLocks(int holderPid) {
        List<ObservedBackend> backends = jdbc.query("""
                select pid, wait_event_type, query, pg_blocking_pids(pid) as blocking_pids
                from pg_stat_activity
                where datname = current_database()
                  and pid <> ?
                """, (rs, row) -> new ObservedBackend(
                rs.getInt("pid"),
                rs.getString("wait_event_type"),
                rs.getString("query"),
                blockingPids(rs.getArray("blocking_pids"))), holderPid);
        List<LockWaitGraph.Waiter> lockWaiters = new ArrayList<>();
        Set<Integer> organizationStatements = new LinkedHashSet<>();
        for (ObservedBackend backend : backends) {
            if (!"Lock".equals(backend.waitEventType())) {
                continue;
            }
            lockWaiters.add(new LockWaitGraph.Waiter(backend.pid(), backend.blockingPids()));
            if (backend.query() != null && ORGANIZATION_LOCK_SQL.equals(backend.query().trim())) {
                organizationStatements.add(backend.pid());
            }
        }
        Set<Integer> chain = LockWaitGraph.pidsTransitivelyBlockedBy(holderPid, lockWaiters);
        return new ObservedLocks(chain, organizationStatements, chain.size() == 2 && chain.equals(organizationStatements));
    }

    private static int[] blockingPids(Array value) throws SQLException {
        if (value == null || value.getArray() == null) {
            return new int[0];
        }
        Object raw = value.getArray();
        if (raw instanceof int[] primitive) {
            return primitive;
        }
        if (raw instanceof Integer[] boxed) {
            int[] pids = new int[boxed.length];
            for (int index = 0; index < boxed.length; index++) {
                pids[index] = boxed[index];
            }
            return pids;
        }
        if (raw instanceof Long[] boxed) {
            int[] pids = new int[boxed.length];
            for (int index = 0; index < boxed.length; index++) {
                pids[index] = Math.toIntExact(boxed[index]);
            }
            return pids;
        }
        if (raw instanceof Number[] boxed) {
            int[] pids = new int[boxed.length];
            for (int index = 0; index < boxed.length; index++) {
                pids[index] = boxed[index].intValue();
            }
            return pids;
        }
        throw new IllegalStateException("Unexpected pg_blocking_pids value " + raw.getClass().getName());
    }

    private static void recordRace(int holderPid, Set<Integer> waiters, int leftStatus, int rightStatus, int admins, int revoked)
            throws java.io.IOException {
        String line = "last-admin-race holderPid=" + holderPid
                + " waiterPids=" + waiters
                + " linkedToHolder=true"
                + " http=" + leftStatus + "," + rightStatus
                + " activeAdmins=" + admins
                + " roleRevoked=" + revoked;
        System.out.println(line);
        Path report = Path.of("build", "reports", "last-admin-race.txt");
        Files.createDirectories(report.getParent());
        Files.writeString(report, line + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static final String ORGANIZATION_LOCK_SQL = "select id from organizations.organization where id = $1 for update";

    private record ObservedBackend(int pid, String waitEventType, String query, int[] blockingPids) {
    }

    private record ObservedLocks(Set<Integer> chain, Set<Integer> organizationStatements, boolean confirmed) {
        static ObservedLocks empty() {
            return new ObservedLocks(Set.of(), Set.of(), false);
        }
    }

    private void assertHashEquals(String username, String expectedHash) {
        Boolean unchanged = jdbc.queryForObject("""
                select password_hash = ?
                   and password_hash not like '{bcrypt-sha256-v1}%'
                from identity.staff_user
                where username_normalized = ?
                """, Boolean.class, expectedHash, username);
        assertThat(unchanged).isTrue();
    }

    private int liveSessions(UUID staffUserId) {
        return jdbc.queryForObject("""
                select count(*) from identity.staff_session
                where staff_user_id = ? and revoked_at is null and expires_at > clock_timestamp()
                """, Integer.class, staffUserId);
    }

    private void assertRejectedPassword(String password) {
        String username = user("bad");
        ApiResponse rejected = post("/v1/staff/accounts", credentials(username, password), null, null);
        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.body()).contains("VALIDATION_ERROR");
        assertThat(jdbc.queryForObject("select count(*) from identity.staff_user where username_normalized = ?", Integer.class, username))
                .isZero();
    }

    private void assertRegistered(String prefix, String password) throws Exception {
        String username = user(prefix);
        ApiResponse registered = post("/v1/staff/accounts", credentials(username, password), null, null);
        assertThat(registered.status()).isEqualTo(201);
        assertThat(registered.body()).doesNotContain(password);
        String hash = jdbc.queryForObject(
                "select password_hash from identity.staff_user where username_normalized = ?", String.class, username);
        assertThat(hash).startsWith("{bcrypt-sha256-v1}$2").doesNotContain(password);
        ApiResponse logged = post("/v1/staff/sessions", credentials(username, password), null, null);
        assertThat(logged.status()).isEqualTo(200);
        assertThat(logged.body()).doesNotContain(password);
        assertThat(post("/v1/staff/sessions", credentials(username, "wrong-password-value"), null, null).status()).isEqualTo(401);
    }

    private UUID apply(String token) throws Exception {
        return apply(token, VALID_INN);
    }

    private UUID apply(String token, String inn) throws Exception {
        ApiResponse response = post("/v1/organizations", """
                {"inn":"%s","legalName":"Legal Name","displayName":"Shop","contactName":"Contact","contactEmail":"contact@example.test","timezoneId":"Europe/Moscow"}
                """.formatted(inn), token, null);
        assertThat(response.status()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).get("organizationId").asText());
    }

    private void approve(UUID organizationId) throws Exception {
        StaffSession platform = registerAndLogin();
        confirmTotp(platform.accessToken());
        jdbc.update("insert into identity.platform_role (staff_user_id) values (?)", platform.staffUserId());
        assertThat(post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", platform.accessToken(), platformGrant(platform.accessToken())).status())
                .isEqualTo(200);
    }

    private String platformGrant(String token) throws Exception {
        return platformGrant(token, 0);
    }

    private String platformGrant(String token, int stepOffset) throws Exception {
        ApiResponse granted = post("/v1/staff/mfa/admin-grants",
                "{\"scopeType\":\"PLATFORM\",\"code\":\"" + currentCode(token, stepOffset) + "\"}", token, null);
        assertThat(granted.status()).isEqualTo(200);
        return json.readTree(granted.body()).get("adminGrant").asText();
    }

    private UUID location(UUID organizationId, String token, String grant, String name) throws Exception {
        ApiResponse response = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"" + name + "\",\"addressText\":\"Street 1\"}", token, grant);
        assertThat(response.status()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).get("locationId").asText());
    }

    private void acceptAdmin(UUID organizationId, String token, String grant, StaffSession invitee) throws Exception {
        String invite = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", token, grant).body()).get("inviteToken").asText();
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + invite + "\"}", invitee.accessToken(), null).status())
                .isEqualTo(200);
    }

    private void acceptBarista(UUID organizationId, UUID locationId, String token, String grant, StaffSession invitee) throws Exception {
        String invite = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + locationId + "\"}", token, grant).body()).get("inviteToken").asText();
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + invite + "\"}", invitee.accessToken(), null).status())
                .isEqualTo(200);
    }

    private void suspend(UUID organizationId) {
        assertThat(jdbc.update("update organizations.organization set approval_status = 'SUSPENDED' where id = ? and approval_status = 'APPROVED'", organizationId))
                .isEqualTo(1);
    }

    private static void assertRejected(ApiResponse response) {
        assertThat(response.status()).isEqualTo(403);
        assertThat(response.body()).contains("ORGANIZATION_SUSPENDED");
    }

    private int auditCount(UUID organizationId, String action) {
        return jdbc.queryForObject(
                "select count(*) from infrastructure.audit_event where organization_id = ? and action = ?",
                Integer.class, organizationId, action);
    }

    private int grantCount(UUID organizationId) {
        return jdbc.queryForObject("select count(*) from identity.admin_grant where organization_id = ?", Integer.class, organizationId);
    }

    private int locationCount(UUID organizationId) {
        return jdbc.queryForObject("select count(*) from organizations.location where organization_id = ?", Integer.class, organizationId);
    }

    private long version(UUID organizationId) {
        return jdbc.queryForObject("select version from organizations.organization where id = ?", Long.class, organizationId);
    }

    private int activeAdmins(UUID organizationId) {
        return jdbc.queryForObject("""
                select count(*) from organizations.staff_role r
                join identity.staff_user u on u.id = r.staff_user_id
                where r.organization_id = ? and r.role = 'ADMIN' and r.status = 'ACTIVE' and u.status = 'ACTIVE'
                """, Integer.class, organizationId);
    }

    private static String assignment(UUID organizationId, UUID staffUserId, UUID locationId) {
        return "/v1/organizations/" + organizationId + "/staff/" + staffUserId + "/locations/" + locationId + "/assignment";
    }

    private static String user(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String credentials(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }

    private ApiResponse[] race(CallableResponse first, CallableResponse second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ApiResponse> left = executor.submit(() -> waitAndCall(ready, start, first));
            Future<ApiResponse> right = executor.submit(() -> waitAndCall(ready, start, second));
            ready.await();
            start.countDown();
            return new ApiResponse[] {left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS)};
        } finally {
            executor.shutdownNow();
        }
    }

    private static ApiResponse waitAndCall(CountDownLatch ready, CountDownLatch start, CallableResponse call) throws Exception {
        ready.countDown();
        start.await();
        return call.call();
    }

    @FunctionalInterface
    interface CallableResponse {
        ApiResponse call() throws Exception;
    }
}
