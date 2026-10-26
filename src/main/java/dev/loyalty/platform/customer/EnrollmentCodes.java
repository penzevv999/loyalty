package dev.loyalty.platform.customer;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class EnrollmentCodes {

    public static final String CODE_PATTERN = "^[A-Za-z0-9_-]{22,64}$";

    private EnrollmentCodes() {
    }

    public static boolean acceptable(String code) {
        return code != null && code.matches(CODE_PATTERN);
    }

    public static void issue(JdbcClient jdbc, UUID organizationId) {
        jdbc.sql("""
                insert into customers.organization_enrollment (organization_id, code)
                values (:organization, :code)
                on conflict (organization_id) do nothing
                """)
                .param("organization", organizationId)
                .param("code", CustomerTokens.url(CustomerTokens.RECOVERY_BYTES))
                .update();
    }

    public static void ensure(JdbcTemplate jdbc, UUID organizationId, String code) {
        jdbc.update("""
                insert into customers.organization_enrollment (organization_id, code)
                values (?, ?)
                on conflict (organization_id) do nothing
                """, organizationId, code);
    }
}
