package dev.loyalty.platform.bootstrap;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import javax.sql.DataSource;

import dev.loyalty.platform.infrastructure.observability.NeighborPackageProbe;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class FlywayHealthIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @LocalServerPort
    int port;

    @Autowired
    Flyway flyway;

    @Autowired
    NeighborPackageProbe neighborPackageProbe;

    @Autowired
    DataSource dataSource;

    @Test
    void flywayAppliesInfrastructureSchemaOnceAndHealthIsUp() throws Exception {
        assertThat(historyCount()).isEqualTo(10);
        assertThat(appliedVersions()).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        assertThat(appliedSuccessfully()).isTrue();
        assertThat(infrastructureSchemaExists()).isTrue();

        flyway.migrate();

        assertThat(historyCount()).isEqualTo(10);
        assertThat(status("/actuator/health")).isEqualTo("UP");
        assertThat(status("/actuator/health/liveness")).isEqualTo("UP");
        assertThat(status("/actuator/health/readiness")).isEqualTo("UP");
        assertThat(neighborPackageProbe).isNotNull();
        assertThat(neighborPackageProbe.getClass().getPackageName())
                .isEqualTo("dev.loyalty.platform.infrastructure.observability");
    }

    private String status(String path) {
        ResponseEntity<Map> response = client().get()
                .uri(path)
                .retrieve()
                .toEntity(Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        return String.valueOf(response.getBody().get("status"));
    }

    private RestClient client() {
        return RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
    }

    private int historyCount() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("select count(*) from flyway_schema_history")) {
            assertThat(resultSet.next()).isTrue();
            return resultSet.getInt(1);
        }
    }

    private java.util.List<String> appliedVersions() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "select version from flyway_schema_history order by installed_rank")) {
            java.util.List<String> versions = new java.util.ArrayList<>();
            while (resultSet.next()) {
                versions.add(resultSet.getString(1));
            }
            return versions;
        }
    }

    private boolean appliedSuccessfully() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "select bool_and(success) from flyway_schema_history")) {
            assertThat(resultSet.next()).isTrue();
            return resultSet.getBoolean(1);
        }
    }

    private boolean infrastructureSchemaExists() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "select 1 from information_schema.schemata where schema_name = 'infrastructure'")) {
            return resultSet.next();
        }
    }
}
