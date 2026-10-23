package dev.loyalty.platform.pr002;

import java.util.UUID;

import dev.loyalty.platform.infrastructure.audit.AuditWriter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class AssignmentAuditRollbackIT extends Pr002ApiTest {

    @MockitoBean
    AuditWriter audit;

    @Test
    void failedAssignmentAuditRollsBackTheAssignment() throws Exception {
        StaffSession admin = registerAndLogin();
        confirmTotp(admin.accessToken());
        UUID organizationId = apply(admin.accessToken());
        approve(organizationId);
        String grant = organizationGrant(admin.accessToken(), organizationId);
        UUID locationId = UUID.fromString(json.readTree(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Shop\",\"addressText\":\"Street 1\"}", admin.accessToken(), grant).body()).get("locationId").asText());
        StaffSession barista = registerAndLogin();
        String invite = json.readTree(post("/v1/organizations/" + organizationId + "/invitations",
                "{\"role\":\"BARISTA\",\"locationId\":\"" + locationId + "\"}", admin.accessToken(), grant).body()).get("inviteToken").asText();
        assertThat(post("/v1/invitations/accept", "{\"inviteToken\":\"" + invite + "\"}", barista.accessToken(), null).status())
                .isEqualTo(200);

        UUID second = UUID.fromString(json.readTree(post("/v1/organizations/" + organizationId + "/locations",
                "{\"name\":\"Second\",\"addressText\":\"Street 2\"}", admin.accessToken(), grant).body()).get("locationId").asText());
        Mockito.doThrow(new IllegalStateException("audit failed")).when(audit).append(
                any(), any(), eq("ASSIGNMENT_ADDED"), eq("LOCATION_ASSIGNMENT"), any(), any(), any());

        ApiResponse failed = exchange(HttpMethod.PUT,
                "/v1/organizations/" + organizationId + "/staff/" + barista.staffUserId() + "/locations/" + second + "/assignment",
                null, admin.accessToken(), grant);
        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.body()).contains("INTERNAL_ERROR");
        assertThat(jdbc.queryForObject("""
                select count(*) from organizations.location_assignment
                where organization_id = ? and location_id = ?
                """, Integer.class, organizationId, second)).isZero();
    }

    private UUID apply(String token) throws Exception {
        ApiResponse response = post("/v1/organizations", """
                {"inn":"%s","legalName":"Legal Name","displayName":"Shop","contactName":"Contact","contactEmail":"contact@example.test","timezoneId":"Europe/Moscow"}
                """.formatted(VALID_INN), token, null);
        assertThat(response.status()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).get("organizationId").asText());
    }

    private void approve(UUID organizationId) throws Exception {
        StaffSession platform = registerAndLogin();
        confirmTotp(platform.accessToken());
        jdbc.update("insert into identity.platform_role (staff_user_id) values (?)", platform.staffUserId());
        String code = currentCode(platform.accessToken());
        ApiResponse granted = post("/v1/staff/mfa/admin-grants", "{\"scopeType\":\"PLATFORM\",\"code\":\"" + code + "\"}", platform.accessToken(), null);
        assertThat(granted.status()).isEqualTo(200);
        String grant = json.readTree(granted.body()).get("adminGrant").asText();
        assertThat(post("/v1/platform/organizations/" + organizationId + "/decisions",
                "{\"decision\":\"APPROVE\",\"reason\":\"reviewed\"}", platform.accessToken(), grant).status()).isEqualTo(200);
    }
}
