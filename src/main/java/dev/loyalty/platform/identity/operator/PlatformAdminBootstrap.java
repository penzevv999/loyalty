package dev.loyalty.platform.identity.operator;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import dev.loyalty.platform.identity.domain.StaffCredentials;
import dev.loyalty.platform.infrastructure.audit.AuditWriter;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlatformAdminBootstrap {

    private final JdbcClient jdbc;
    private final PasswordEncoder passwordEncoder;
    private final AuditWriter audit;
    private final Environment environment;
    private final Clock clock;

    public PlatformAdminBootstrap(
            JdbcClient jdbc,
            PasswordEncoder passwordEncoder,
            AuditWriter audit,
            Environment environment,
            Clock clock) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.environment = environment;
        this.clock = clock;
    }

    @Transactional
    public void bootstrap() {
        if (!OperatorBootstrapMain.isArmed()) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Platform administrator bootstrap is not armed");
        }
        if (!environment.matchesProfiles("prod") || environment.matchesProfiles("local") || environment.matchesProfiles("test")) {
            throw DomainFailure.of(403, "ACCESS_DENIED", "Platform administrator bootstrap requires the prod profile");
        }
        String username = System.getenv("APP_OPERATOR_BOOTSTRAP_USERNAME");
        String password = System.getenv("APP_OPERATOR_BOOTSTRAP_PASSWORD");
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw OperatorBootstrapMain.missingSecrets();
        }
        String normalized = StaffCredentials.normalizeUsername(username);
        StaffCredentials.requireNewPassword(password);
        jdbc.sql("select pg_advisory_xact_lock(20261020, 1)").query((rs, row) -> 1).single();
        Integer existing = jdbc.sql("""
                select count(*) from identity.platform_role where status = 'ACTIVE'
                """)
                .query(Integer.class)
                .single();
        if (existing > 0) {
            throw DomainFailure.of(409, "STATE_CONFLICT", "Platform administrator already exists");
        }
        UUID userId = jdbc.sql("""
                insert into identity.staff_user (username_normalized, password_hash, password_changed_at, created_at, updated_at)
                values (:username, :passwordHash, :now, :now, :now)
                returning id
                """)
                .param("username", normalized)
                .param("passwordHash", passwordEncoder.encode(password))
                .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .query(UUID.class)
                .single();
        jdbc.sql("""
                insert into identity.platform_role (staff_user_id, role, status)
                values (:userId, 'PLATFORM_ADMIN', 'ACTIVE')
                """)
                .param("userId", userId)
                .update();
        UUID correlation = UUID.randomUUID();
        audit.append(null, userId, "STAFF_REGISTERED", "STAFF_USER", userId, correlation);
        audit.append(null, userId, "ROLE_GRANTED", "PLATFORM_ROLE", userId, correlation);
    }
}
