package dev.loyalty.platform.infrastructure.audit;

import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class JdbcAuditWriter implements AuditWriter {

    static final Set<String> ACTIONS = Set.of(
            "STAFF_REGISTERED",
            "SESSION_LOGIN_SUCCESS",
            "SESSION_LOGIN_FAIL",
            "SESSION_REVOKED",
            "TOTP_ENROLLED",
            "TOTP_CONFIRMED",
            "ADMIN_GRANT_ISSUED",
            "ORGANIZATION_APPLIED",
            "ORGANIZATION_APPROVED",
            "ORGANIZATION_REJECTED",
            "ORGANIZATION_SUSPENDED",
            "LOCATION_CREATED",
            "LOCATION_ARCHIVED",
            "LOCATION_RESTORED",
            "INVITE_CREATED",
            "INVITE_REVOKED",
            "INVITE_ACCEPTED",
            "ROLE_GRANTED",
            "ROLE_REVOKED",
            "ASSIGNMENT_ADDED",
            "ASSIGNMENT_DEACTIVATED",
            "STAFF_PASSWORD_RESET",
            "PURCHASE_AUTHORIZATION_OPENED",
            "PURCHASE_COMPLETED",
            "PURCHASE_CANCELLED"
    );

    static final Set<String> TARGETS = Set.of(
            "STAFF_USER",
            "STAFF_SESSION",
            "MFA_TOTP",
            "ADMIN_GRANT",
            "PLATFORM_ROLE",
            "ORGANIZATION",
            "LOCATION",
            "INVITATION",
            "STAFF_ROLE",
            "LOCATION_ASSIGNMENT",
            "PURCHASE_AUTHORIZATION"
    );

    private final JdbcClient jdbc;

    public JdbcAuditWriter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(
            UUID organizationId,
            UUID actorUserId,
            String action,
            String targetType,
            UUID targetId,
            UUID correlationId,
            UUID subjectStaffUserId) {
        if (!ACTIONS.contains(action) || !TARGETS.contains(targetType) || correlationId == null) {
            throw new IllegalArgumentException("Audit record is not allowlisted");
        }
        if (subjectStaffUserId == null) {
            insert(organizationId, actorUserId, action, targetType, targetId, correlationId, "{}");
            return;
        }
        insert(organizationId, actorUserId, action, targetType, targetId, correlationId,
                "{\"staffUserId\":\"" + subjectStaffUserId + "\"}");
    }

    private void insert(
            UUID organizationId,
            UUID actorUserId,
            String action,
            String targetType,
            UUID targetId,
            UUID correlationId,
            String metadata) {
        jdbc.sql("""
                insert into infrastructure.audit_event
                    (organization_id, actor_user_id, action, target_type, target_id, correlation_id, metadata)
                values
                    (:organizationId, :actorUserId, :action, :targetType, :targetId, :correlationId, cast(:metadata as jsonb))
                """)
                .param("organizationId", organizationId)
                .param("actorUserId", actorUserId)
                .param("action", action)
                .param("targetType", targetType)
                .param("targetId", targetId)
                .param("correlationId", correlationId)
                .param("metadata", metadata)
                .update();
    }
}
