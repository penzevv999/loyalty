package dev.loyalty.platform.bootstrap;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import javax.sql.DataSource;

import dev.loyalty.platform.LoyaltyPlatformApplication;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class ValidProductionStartupIT {

    @Test
    void productionProfileStartsWhenOnlyCanonicalCredentialsAreSet() throws Exception {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
            postgres.withUsername("loyalty");
            postgres.withPassword("review-valid-prod-secret");
            postgres.start();

            SpringApplication application = new SpringApplication(LoyaltyPlatformApplication.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            try (ConfigurableApplicationContext context = application.run(
                    "--spring.profiles.active=prod",
                    "--app.security.dev-credentials-enabled=false",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=review-valid-prod-secret",
                    "--spring.datasource.hikari.maximum-pool-size=4",
                    "--spring.flyway.baseline-on-migrate=false"
            )) {
                DataSource dataSource = context.getBean(DataSource.class);
                Flyway flyway = context.getBean(Flyway.class);
                assertThat(context.getBeansOfType(SimpleDriverDataSource.class)).isEmpty();
                assertThat(flyway.getConfiguration().getDataSource()).isSameAs(dataSource);
                assertThat(infrastructureSchemaExists(dataSource)).isTrue();
                assertThat(context.getBean(dev.loyalty.platform.infrastructure.observability.NeighborPackageProbe.class))
                        .isNotNull();
            }
        }
    }

    private static boolean infrastructureSchemaExists(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "select 1 from information_schema.schemata where schema_name = 'infrastructure'")) {
            return resultSet.next();
        }
    }
}
