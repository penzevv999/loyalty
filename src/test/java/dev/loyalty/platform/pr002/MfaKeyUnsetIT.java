package dev.loyalty.platform.pr002;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class MfaKeyUnsetIT {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", Pr002ApiTest.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", Pr002ApiTest.POSTGRES::getUsername);
        registry.add("spring.datasource.password", Pr002ApiTest.POSTGRES::getPassword);
        registry.add("app.security.totp-encryption-key", () -> "");
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void enrollmentConfirmAndGrantFailClosedWithoutATotpKey() {
        String username = "mfa" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ApiResponse registered = post("/v1/staff/accounts", credentials(username), null);
        assertThat(registered.status()).isEqualTo(201);
        UUID staffUserId = UUID.fromString(registered.body().split("\"staffUserId\":\"")[1].substring(0, 36));
        ApiResponse logged = post("/v1/staff/sessions", credentials(username), null);
        assertThat(logged.status()).isEqualTo(200);
        String token = logged.body().split("\"accessToken\":\"")[1].split("\"")[0];

        ApiResponse enrolled = post("/v1/staff/mfa/totp/enroll", null, token);
        assertThat(enrolled.status()).isEqualTo(503);
        assertThat(enrolled.body()).contains("SERVICE_UNAVAILABLE").doesNotContain("secret");
        assertThat(jdbc.queryForObject("select count(*) from identity.mfa_totp where staff_user_id = ?", Integer.class, staffUserId))
                .isZero();

        jdbc.update("""
                insert into identity.mfa_totp
                    (staff_user_id, secret_ciphertext, encryption_key_version, state, confirmed_at)
                values (?, ?, 1, 'ACTIVE', clock_timestamp())
                """, staffUserId, new byte[29]);
        ApiResponse confirmed = post("/v1/staff/mfa/totp/confirm", "{\"code\":\"000000\"}", token);
        assertThat(confirmed.status()).isEqualTo(503);
        assertThat(confirmed.body()).contains("SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("select last_accepted_step from identity.mfa_totp where staff_user_id = ?", Long.class, staffUserId))
                .isNull();

        ApiResponse granted = post("/v1/staff/mfa/admin-grants",
                "{\"scopeType\":\"PLATFORM\",\"code\":\"000000\"}", token);
        assertThat(granted.status()).isEqualTo(503);
        assertThat(granted.body()).contains("SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("""
                select count(*) from identity.admin_grant g
                join identity.staff_session s on s.id = g.staff_session_id
                where s.staff_user_id = ?
                """, Integer.class, staffUserId)).isZero();
    }

    private ApiResponse post(String path, String body, String token) {
        var request = RestClient.builder().baseUrl("http://127.0.0.1:" + port).build()
                .method(HttpMethod.POST)
                .uri(path)
                .headers(headers -> {
                    if (body != null) {
                        headers.set("Content-Type", "application/json");
                    }
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                });
        if (body != null) {
            request.body(body);
        }
        return request.exchange((httpRequest, response) -> new ApiResponse(
                response.getStatusCode().value(),
                new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private static String credentials(String username) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + Pr002ApiTest.PASSWORD + "\"}";
    }

    private record ApiResponse(int status, String body) {
    }
}
