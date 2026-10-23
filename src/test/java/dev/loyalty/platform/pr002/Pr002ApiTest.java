package dev.loyalty.platform.pr002;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import dev.loyalty.platform.identity.domain.Base32;
import dev.loyalty.platform.identity.domain.TotpCodes;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
abstract class Pr002ApiTest {

    static final String PASSWORD = "local-test-example-strong-password";
    static final String VALID_INN = "7707083893";
    static final String VALID_INN_12 = "500100732259";

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.security.totp-encryption-key", Pr002ApiTest::totpKey);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    private RestClient client;

    protected RestClient client() {
        if (client == null) {
            client = RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
        }
        return client;
    }

    protected ApiResponse exchange(HttpMethod method, String path, String body, String token, String grant) {
        var request = client().method(method)
                .uri(path)
                .headers(headers -> {
                    if (body != null) {
                        headers.set("Content-Type", "application/json");
                    }
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                    if (grant != null) {
                        headers.set("X-Admin-Grant", grant);
                    }
                });
        if (body != null) {
            request.body(body);
        }
        return request.exchange((httpRequest, response) -> new ApiResponse(
                        response.getStatusCode().value(),
                        new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8),
                        response.getHeaders().getFirst("Cache-Control")));
    }

    protected ApiResponse post(String path, String body, String token, String grant) {
        return exchange(HttpMethod.POST, path, body, token, grant);
    }

    protected StaffSession registerAndLogin() throws Exception {
        String username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        ApiResponse registered = post("/v1/staff/accounts", credentials(username), null, null);
        if (registered.status() != 201) {
            throw new AssertionError(registered.body());
        }
        ApiResponse logged = post("/v1/staff/sessions", credentials(username), null, null);
        if (logged.status() != 200) {
            throw new AssertionError(logged.body());
        }
        JsonNode body = json.readTree(logged.body());
        return new StaffSession(
                UUID.fromString(json.readTree(registered.body()).get("staffUserId").asText()),
                username,
                body.get("accessToken").asText(),
                Instant.parse(body.get("expiresAt").asText()));
    }

    protected String confirmTotp(String token) throws Exception {
        ApiResponse enrolled = post("/v1/staff/mfa/totp/enroll", null, token, null);
        if (enrolled.status() != 200) {
            throw new AssertionError(enrolled.body());
        }
        String secret = json.readTree(enrolled.body()).get("secret").asText();
        long step = TotpCodes.step(Instant.now()) - 1;
        String code = TotpCodes.code(Base32.decode(secret), step);
        ApiResponse confirmed = post("/v1/staff/mfa/totp/confirm", "{\"code\":\"" + code + "\"}", token, null);
        if (confirmed.status() != 204) {
            throw new AssertionError(confirmed.body());
        }
        return secret;
    }

    protected String organizationGrant(String token, UUID organizationId) throws Exception {
        return organizationGrant(token, organizationId, 0);
    }

    protected String organizationGrant(String token, UUID organizationId, int stepOffset) throws Exception {
        String code = currentCode(token, stepOffset);
        ApiResponse granted = post("/v1/staff/mfa/admin-grants",
                "{\"scopeType\":\"ORGANIZATION\",\"organizationId\":\"" + organizationId + "\",\"code\":\"" + code + "\"}",
                token, null);
        if (granted.status() != 200) {
            throw new AssertionError(granted.body());
        }
        return json.readTree(granted.body()).get("adminGrant").asText();
    }

    protected String currentCode(String token) {
        return currentCode(token, 0);
    }

    protected String currentCode(String token, int stepOffset) {
        byte[] ciphertext = jdbc.queryForObject(
                "select secret_ciphertext from identity.mfa_totp where staff_user_id = (select staff_user_id from identity.staff_session where token_sha256 = ?)",
                byte[].class,
                sha(token));
        byte[] secret = dev.loyalty.platform.identity.domain.AesGcm.decrypt(Base64.getDecoder().decode(totpKey()), ciphertext);
        return TotpCodes.code(secret, TotpCodes.step(Instant.now()) + stepOffset);
    }

    protected static String credentials(String username) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}";
    }

    protected static String totpKey() {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 0x42);
        return Base64.getEncoder().encodeToString(key);
    }

    private static byte[] sha(String token) {
        return dev.loyalty.platform.identity.domain.OpaqueTokens.sha256(token).orElseThrow();
    }

    record ApiResponse(int status, String body, String cacheControl) {
    }

    record StaffSession(UUID staffUserId, String username, String accessToken, Instant expiresAt) {
    }
}
