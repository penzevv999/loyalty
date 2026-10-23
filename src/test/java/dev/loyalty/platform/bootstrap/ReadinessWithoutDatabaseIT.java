package dev.loyalty.platform.bootstrap;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class ReadinessWithoutDatabaseIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @LocalServerPort
    int port;

    @Test
    void readinessIsDownWhenPostgresStops() {
        assertThat(status("/actuator/health/readiness").getStatusCode().value()).isEqualTo(200);
        assertThat(bodyStatus(status("/actuator/health/readiness"))).isEqualTo("UP");

        POSTGRES.stop();

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            ResponseEntity<Map> readiness = status("/actuator/health/readiness");
            assertThat(readiness.getStatusCode().value()).isEqualTo(503);
            assertThat(bodyStatus(readiness)).isEqualTo("DOWN");
        });

        ResponseEntity<Map> liveness = status("/actuator/health/liveness");
        assertThat(liveness.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyStatus(liveness)).isEqualTo("UP");
    }

    private ResponseEntity<Map> status(String path) {
        return client().get()
                .uri(path)
                .retrieve()
                .onStatus(HttpStatusCode::isError, (request, response) -> {
                })
                .toEntity(Map.class);
    }

    private static String bodyStatus(ResponseEntity<Map> response) {
        assertThat(response.getBody()).isNotNull();
        return String.valueOf(response.getBody().get("status"));
    }

    private RestClient client() {
        return RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
    }
}
