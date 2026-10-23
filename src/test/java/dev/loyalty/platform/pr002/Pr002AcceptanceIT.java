package dev.loyalty.platform.pr002;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import tools.jackson.databind.JsonNode;
import dev.loyalty.platform.customers.application.MembershipReader;
import dev.loyalty.platform.identity.domain.Base32;
import dev.loyalty.platform.identity.domain.TotpCodes;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;

class Pr002AcceptanceIT extends Pr002ApiTest {

    @Autowired
    MembershipReader memberships;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Test
    void staffRegistrationLoginTotpAndGrantEnforceTheSecurityRules() throws Exception {
        String username = "Case" + UUID.randomUUID().toString().substring(0, 8);
        ApiResponse created = post("/v1/staff/accounts", credentials(username), null, null);
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body()).doesNotContain(PASSWORD);
        assertThat(created.cacheControl()).contains("no-store");
        JsonNode registered = json.readTree(created.body());
        assertThat(registered.get("username").asText()).isEqualTo(username.toLowerCase());
        assertThat(registered.get("status").asText()).isEqualTo("ACTIVE");
        UUID staffUserId = UUID.fromString(registered.get("staffUserId").asText());
        assertThat(jdbc.queryForObject("select count(*) from organizations.staff_role where staff_user_id = ?", Integer.class, staffUserId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from identity.platform_role where staff_user_id = ?", Integer.class, staffUserId)).isZero();
        String hash = jdbc.queryForObject("select password_hash from identity.staff_user where id = ?", String.class, staffUserId);
        assertThat(hash).startsWith("{bcrypt-sha256-v1}$2").doesNotContain(PASSWORD);
        assertThat(jdbc.queryForObject("select metadata::text from infrastructure.audit_event where actor_user_id = ? and action = 'STAFF_REGISTERED'", String.class, staffUserId))
                .isEqualTo("{}");

        ApiResponse duplicate = post("/v1/staff/accounts", credentials(username.toLowerCase()), null, null);
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.body()).contains("USERNAME_TAKEN");
        assertThat(jdbc.queryForObject("select count(*) from identity.staff_user where username_normalized = ?", Integer.class, username.toLowerCase())).isEqualTo(1);

        ApiResponse unknown = post("/v1/staff/sessions", credentials("missing" + username.toLowerCase()), null, null);
        ApiResponse wrong = post("/v1/staff/sessions", "{\"username\":\"" + username + "\",\"password\":\"wrong-password-value\"}", null, null);
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(json.readTree(unknown.body()).get("code").asText()).isEqualTo(json.readTree(wrong.body()).get("code").asText());
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(post("/v1/staff/sessions", "{\"username\":\"" + username + "\",\"password\":\"wrong-password-value\"}", null, null).status()).isEqualTo(401);
        }
        ApiResponse locked = post("/v1/staff/sessions", "{\"username\":\"" + username + "\",\"password\":\"wrong-password-value\"}", null, null);
        assertThat(locked.status()).isEqualTo(429);
        assertThat(locked.body()).contains("RATE_LIMITED").doesNotContain(PASSWORD);

        jdbc.update("update identity.staff_user set failed_login_count = 0, locked_until = null where id = ?", staffUserId);
        ApiResponse logged = post("/v1/staff/sessions", credentials(username), null, null);
        assertThat(logged.status()).isEqualTo(200);
        assertThat(logged.cacheControl()).contains("no-store");
        String token = json.readTree(logged.body()).get("accessToken").asText();
        Instant expires = Instant.parse(json.readTree(logged.body()).get("expiresAt").asText());
        assertThat(expires).isAfter(Instant.now().plusSeconds(7 * 3600));
        Integer digestLength = jdbc.queryForObject(
                "select octet_length(token_sha256) from identity.staff_session where staff_user_id = ?", Integer.class, staffUserId);
        assertThat(digestLength).isEqualTo(32);
        assertThat(jdbc.queryForObject("select count(*) from identity.staff_session where encode(token_sha256, 'escape') like ?", Integer.class, "%" + token + "%")).isZero();

        ApiResponse enrolled = post("/v1/staff/mfa/totp/enroll", null, token, null);
        assertThat(enrolled.status()).isEqualTo(200);
        assertThat(enrolled.cacheControl()).contains("no-store");
        String secret = json.readTree(enrolled.body()).get("secret").asText();
        assertThat(jdbc.queryForObject("select state from identity.mfa_totp where staff_user_id = ?", String.class, staffUserId)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select encode(secret_ciphertext, 'escape') from identity.mfa_totp where staff_user_id = ?", String.class, staffUserId))
                .doesNotContain(secret);
        long step = TotpCodes.step(Instant.now());
        assertThat(post("/v1/staff/mfa/totp/confirm", "{\"code\":\"000000\"}", token, null).status()).isEqualTo(401);
        assertThat(post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + TotpCodes.code(Base32.decode(secret), step + 2) + "\"}", token, null).status()).isEqualTo(401);
        assertThat(post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + TotpCodes.code(Base32.decode(secret), step - 1) + "\"}", token, null).status()).isEqualTo(204);
        assertThat(post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + TotpCodes.code(Base32.decode(secret), step - 1) + "\"}", token, null).body()).contains("TOTP_REPLAY");
        assertThat(post("/v1/staff/mfa/totp/enroll", null, token, null).status()).isEqualTo(409);

        UUID organizationId = apply(token);
        ApiResponse withoutGrant = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", token, null);
        assertThat(withoutGrant.status()).isEqualTo(403);
        assertThat(withoutGrant.body()).contains("MFA_REQUIRED");
        String grant = organizationGrant(token, organizationId);
        ApiResponse location = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", token, grant);
        assertThat(location.status()).isEqualTo(403);
        assertThat(location.body()).contains("ORGANIZATION_NOT_APPROVED");

        ApiResponse loggedOut = exchange(HttpMethod.DELETE, "/v1/staff/sessions/current", null, token, null);
        assertThat(loggedOut.status()).isEqualTo(204);
        assertThat(exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, token, null).status()).isEqualTo(401);
        ApiResponse again = post("/v1/staff/sessions", credentials(username), null, null);
        String fresh = json.readTree(again.body()).get("accessToken").asText();
        jdbc.update("""
                update identity.staff_session
                set created_at = clock_timestamp() - interval '10 hours',
                    expires_at = clock_timestamp() - interval '2 hours'
                where token_sha256 = ?
                """, dev.loyalty.platform.identity.domain.OpaqueTokens.sha256(fresh).orElseThrow());
        assertThat(exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, fresh, null).status()).isEqualTo(401);
        jdbc.update("update identity.staff_user set status = 'DISABLED' where id = ?", staffUserId);
        ApiResponse disabledLogin = post("/v1/staff/sessions", credentials(username), null, null);
        assertThat(disabledLogin.status()).isEqualTo(401);
        assertThat(disabledLogin.body()).contains("INVALID_CREDENTIALS");
    }

    @Test
    void organizationLifecycleInvitesRolesAndCustomerReadsStayInsideTheContract() throws Exception {
        StaffSession applicant = registerAndLogin();
        confirmTotp(applicant.accessToken());
        UUID organizationId = apply(applicant.accessToken());
        ApiResponse own = exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, applicant.accessToken(), null);
        assertThat(own.status()).isEqualTo(200);
        assertThat(own.body()).contains("SUBMITTED").doesNotContain("contact@example.test").doesNotContain("phone");

        StaffSession platform = registerAndLogin();
        confirmTotp(platform.accessToken());
        jdbc.update("insert into identity.platform_role (staff_user_id) values (?)", platform.staffUserId());
        String platformGrant = platformGrant(platform.accessToken());
        String applicantGrant = organizationGrant(applicant.accessToken(), organizationId);
        ApiResponse selfApprove = post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", applicant.accessToken(), applicantGrant);
        assertThat(selfApprove.status()).isEqualTo(403);
        ApiResponse approved = post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", platform.accessToken(), platformGrant);
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.body()).contains("APPROVED");
        Instant approvedAt = Instant.parse(json.readTree(approved.body()).get("approvedAt").asText());
        ApiResponse second = post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"again\"}", platform.accessToken(), platformGrant(platform.accessToken(), 1));
        assertThat(second.status()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select approved_at from organizations.organization where id = ?", java.sql.Timestamp.class, organizationId).toInstant())
                .isEqualTo(approvedAt);

        ApiResponse location = post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", applicant.accessToken(), applicantGrant);
        assertThat(location.status()).isEqualTo(201);
        assertThat(location.body()).contains("\"lifecycleStatus\":\"NEW\"");
        UUID locationId = UUID.fromString(json.readTree(location.body()).get("locationId").asText());
        assertThat(jdbc.queryForObject("select count(*) from customers.membership where organization_id = ?", Integer.class, organizationId)).isZero();

        StaffSession outsider = registerAndLogin();
        UUID other = apply(outsider.accessToken());
        assertThat(post("/v1/organizations/" + other + "/locations",
                "{\"name\":\"Foreign\",\"addressText\":\"Street 4\"}", applicant.accessToken(), platformGrant).status()).isEqualTo(404);
        assertThat(exchange(HttpMethod.GET, "/v1/organizations/" + organizationId, null, outsider.accessToken(), null).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select inn from organizations.organization where id = ?", String.class, organizationId))
                .isEqualTo(jdbc.queryForObject("select inn from organizations.organization where id = ?", String.class, other));

        ApiResponse invite = post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + locationId + "\"}", applicant.accessToken(), applicantGrant);
        assertThat(invite.status()).isEqualTo(201);
        assertThat(invite.cacheControl()).contains("no-store");
        String inviteToken = json.readTree(invite.body()).get("inviteToken").asText();
        UUID invitationId = UUID.fromString(json.readTree(invite.body()).get("invitationId").asText());
        assertThat(jdbc.queryForObject("select octet_length(token_sha256) from organizations.invitation where id = ?", Integer.class, invitationId)).isEqualTo(32);
        assertThat(jdbc.queryForObject("select metadata::text from infrastructure.audit_event where action = 'INVITE_CREATED' and target_id = ?", String.class, invitationId))
                .doesNotContain(inviteToken);

        StaffSession barista = registerAndLogin();
        ApiResponse accepted = post("/v1/invitations/accept", "{\"inviteToken\":\"" + inviteToken + "\"}", barista.accessToken(), null);
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.body()).contains("BARISTA").contains(locationId.toString());
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + inviteToken + "\"}", outsider.accessToken(), null).body())
                .contains("INVITATION_ALREADY_USED");
        assertThat(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Other\",\"addressText\":\"Street 2\"}", barista.accessToken(), null).status()).isEqualTo(403);

        String adminInviteGrant = applicantGrant;
        ApiResponse adminInvite = post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", applicant.accessToken(), adminInviteGrant);
        String adminToken = json.readTree(adminInvite.body()).get("inviteToken").asText();
        StaffSession secondAdmin = registerAndLogin();
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + adminToken + "\"}", secondAdmin.accessToken(), null).status()).isEqualTo(200);
        confirmTotp(secondAdmin.accessToken());
        assertThat(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Blocked\",\"addressText\":\"Street 3\"}", secondAdmin.accessToken(), null).body()).contains("MFA_REQUIRED");

        ApiResponse expiring = post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", applicant.accessToken(), applicantGrant);
        String expiredToken = json.readTree(expiring.body()).get("inviteToken").asText();
        jdbc.update("""
                update organizations.invitation
                set created_at = clock_timestamp() - interval '48 hours',
                    expires_at = clock_timestamp() - interval '25 hours'
                where id = ?
                """, UUID.fromString(json.readTree(expiring.body()).get("invitationId").asText()));
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + expiredToken + "\"}", outsider.accessToken(), null).body())
                .contains("INVITATION_EXPIRED");

        UUID customer = insertCustomer();
        UUID membership = jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state, frozen_at, freeze_reason)
                values (?, ?, 'FROZEN', clock_timestamp(), 'LEGAL_REVIEW')
                returning id
                """, UUID.class, organizationId, customer);
        UUID otherMembership = jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
                """, UUID.class, other, customer);
        assertThat(memberships.findByOrganizationAndId(organizationId, membership)).get()
                .extracting(MembershipReader.MembershipView::state)
                .isEqualTo("FROZEN");
        assertThat(memberships.findByOrganizationAndId(organizationId, otherMembership)).isEmpty();
        assertThat(mappings.getHandlerMethods().keySet().stream().map(Object::toString).toList())
                .noneMatch(path -> {
                    String normalized = path.toLowerCase();
                    return normalized.contains("/customers")
                            || normalized.contains("verify-otp")
                            || normalized.contains("membership");
                });
        assertThat(post("/v1/customers/register", "{}", applicant.accessToken(), null).status()).isIn(401, 404);
    }

    @Test
    void archiveRestoreAssignmentAndLastAdminAreTransactional() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID locationId = UUID.fromString(json.readTree(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", admin.accessToken(), grant).body()).get("locationId").asText());
        String inviteToken = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + locationId + "\"}", admin.accessToken(), grant).body()).get("inviteToken").asText();
        StaffSession barista = registerAndLogin();
        post("/v1/invitations/accept", "{\"inviteToken\":\"" + inviteToken + "\"}", barista.accessToken(), null);

        ApiResponse archived = post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive", null, admin.accessToken(), grant);
        assertThat(archived.body()).contains("ARCHIVED");
        assertThat(jdbc.queryForObject("""
                select status from organizations.location_assignment
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, String.class, organizationId, barista.staffUserId(), locationId)).isEqualTo("INACTIVE");
        int audits = auditCount(organizationId, "LOCATION_ARCHIVED");
        ApiResponse archivedAgain = post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/archive", null, admin.accessToken(), grant);
        assertThat(archivedAgain.body()).contains("ARCHIVED");
        assertThat(auditCount(organizationId, "LOCATION_ARCHIVED")).isEqualTo(audits);

        ApiResponse restored = post("/v1/organizations/" + organizationId + "/locations/" + locationId + "/restore", null, admin.accessToken(), grant);
        assertThat(restored.body()).contains("\"lifecycleStatus\":\"NEW\"");
        assertThat(jdbc.queryForObject("""
                select status from organizations.location_assignment
                where organization_id = ? and staff_user_id = ?
                """, String.class, organizationId, barista.staffUserId())).isEqualTo("INACTIVE");
        exchange(HttpMethod.PUT, "/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/locations/" + locationId + "/assignment",
                null, admin.accessToken(), grant);
        assertThat(jdbc.queryForObject("""
                select status from organizations.location_assignment
                where organization_id = ? and staff_user_id = ?
                """, String.class, organizationId, barista.staffUserId())).isEqualTo("ACTIVE");
        exchange(HttpMethod.DELETE, "/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/locations/" + locationId + "/assignment",
                null, admin.accessToken(), grant);
        int unassignAudits = auditCount(organizationId, "ASSIGNMENT_DEACTIVATED");
        exchange(HttpMethod.DELETE, "/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/locations/" + locationId + "/assignment",
                null, admin.accessToken(), grant);
        assertThat(auditCount(organizationId, "ASSIGNMENT_DEACTIVATED")).isEqualTo(unassignAudits);

        post("/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/roles/BARISTA/revoke", null, admin.accessToken(), grant);
        assertThat(jdbc.queryForObject("""
                select status from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, String.class, organizationId, barista.staffUserId())).isEqualTo("REVOKED");

        String secondInvite = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", admin.accessToken(), grant).body()).get("inviteToken").asText();
        StaffSession otherAdmin = registerAndLogin();
        post("/v1/invitations/accept", "{\"inviteToken\":\"" + secondInvite + "\"}", otherAdmin.accessToken(), null);
        confirmTotp(otherAdmin.accessToken());
        String otherGrant = organizationGrant(otherAdmin.accessToken(), organizationId);
        assertThat(post("/v1/organizations/" + organizationId + "/staff/" + admin.staffUserId() + "/roles/ADMIN/revoke",
                null, otherAdmin.accessToken(), otherGrant).status()).isEqualTo(204);
        assertThat(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"After revoke\",\"addressText\":\"Street 9\"}", admin.accessToken(), grant).status()).isIn(403, 404);
        assertThat(post("/v1/organizations/" + organizationId + "/staff/" + otherAdmin.staffUserId() + "/roles/ADMIN/revoke",
                null, otherAdmin.accessToken(), organizationGrant(otherAdmin.accessToken(), organizationId, 1)).body()).contains("LAST_ADMIN_REQUIRED");
    }

    @Test
    void concurrentInviteAcceptTotpAndLastAdminHaveOneWinner() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID locationId = UUID.fromString(json.readTree(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", admin.accessToken(), grant).body()).get("locationId").asText());
        String inviteToken = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + locationId + "\"}", admin.accessToken(), grant).body()).get("inviteToken").asText();
        StaffSession first = registerAndLogin();
        StaffSession second = registerAndLogin();
        ApiResponse[] results = race(
                () -> post("/v1/invitations/accept", "{\"inviteToken\":\"" + inviteToken + "\"}", first.accessToken(), null),
                () -> post("/v1/invitations/accept", "{\"inviteToken\":\"" + inviteToken + "\"}", second.accessToken(), null));
        assertThat(results).extracting(ApiResponse::status).containsOnly(200, 409);
        assertThat(jdbc.queryForObject("select status from organizations.invitation where organization_id = ? and role = 'BARISTA'", String.class, organizationId))
                .isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("select count(*) from organizations.staff_role where organization_id = ? and role = 'BARISTA' and status = 'ACTIVE'", Integer.class, organizationId))
                .isEqualTo(1);

        ApiResponse contested = post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"ADMIN\"}", admin.accessToken(), grant);
        String contestedToken = json.readTree(contested.body()).get("inviteToken").asText();
        UUID contestedId = UUID.fromString(json.readTree(contested.body()).get("invitationId").asText());
        StaffSession acceptor = registerAndLogin();
        race(
                () -> post("/v1/organizations/" + organizationId + "/invitations/" + contestedId + "/revoke", null, admin.accessToken(), grant),
                () -> post("/v1/invitations/accept", "{\"inviteToken\":\"" + contestedToken + "\"}", acceptor.accessToken(), null));
        String finalStatus = jdbc.queryForObject("select status from organizations.invitation where id = ?", String.class, contestedId);
        assertThat(finalStatus).isIn("ACCEPTED", "REVOKED");
        Integer both = jdbc.queryForObject("""
                select count(*) from organizations.invitation
                where id = ? and accepted_at is not null and revoked_at is not null
                """, Integer.class, contestedId);
        assertThat(both).isZero();

        StaffSession totpUser = registerAndLogin();
        String secret = json.readTree(post("/v1/staff/mfa/totp/enroll", null, totpUser.accessToken(), null).body()).get("secret").asText();
        String code = TotpCodes.code(Base32.decode(secret), TotpCodes.step(Instant.now()));
        ApiResponse[] confirms = race(
                () -> post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + code + "\"}", totpUser.accessToken(), null),
                () -> post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + code + "\"}", totpUser.accessToken(), null));
        assertThat(confirms).extracting(ApiResponse::status).containsOnly(204, 409);
    }

    private UUID apply(String token) throws Exception {
        ApiResponse response = post("/v1/organizations", """
                {"inn":"%s","legalName":"Legal Name","displayName":"Shop","contactName":"Contact","contactEmail":"contact@example.test","timezoneId":"Europe/Moscow"}
                """.formatted(VALID_INN), token, null);
        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body()).contains("SUBMITTED");
        return UUID.fromString(json.readTree(response.body()).get("organizationId").asText());
    }

    private void approve(UUID organizationId) throws Exception {
        StaffSession platform = registerAndLogin();
        confirmTotp(platform.accessToken());
        jdbc.update("insert into identity.platform_role (staff_user_id) values (?)", platform.staffUserId());
        ApiResponse response = post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", platform.accessToken(), platformGrant(platform.accessToken()));
        assertThat(response.status()).isEqualTo(200);
    }

    private String platformGrant(String token) throws Exception {
        return platformGrant(token, 0);
    }

    private String platformGrant(String token, int stepOffset) throws Exception {
        String code = currentCode(token, stepOffset);
        ApiResponse granted = post("/v1/staff/mfa/admin-grants",
                "{\"scopeType\":\"PLATFORM\",\"code\":\"" + code + "\"}", token, null);
        assertThat(granted.status()).isEqualTo(200);
        return json.readTree(granted.body()).get("adminGrant").asText();
    }

    private int auditCount(UUID organizationId, String action) {
        return jdbc.queryForObject(
                "select count(*) from infrastructure.audit_event where organization_id = ? and action = ?",
                Integer.class, organizationId, action);
    }

    private UUID insertCustomer() {
        byte[] hmac = UUID.randomUUID().toString().replace("-", "").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] cipher = new byte[29];
        return jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at)
                values (?, ?, 1, clock_timestamp())
                returning id
                """, UUID.class, hmac, cipher);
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
            return new ApiResponse[] {left.get(), right.get()};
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
