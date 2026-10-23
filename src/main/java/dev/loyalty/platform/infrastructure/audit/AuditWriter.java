package dev.loyalty.platform.infrastructure.audit;

import java.util.UUID;

public interface AuditWriter {

    void append(
            UUID organizationId,
            UUID actorUserId,
            String action,
            String targetType,
            UUID targetId,
            UUID correlationId,
            UUID subjectStaffUserId);

    default void append(
            UUID organizationId,
            UUID actorUserId,
            String action,
            String targetType,
            UUID targetId,
            UUID correlationId) {
        append(organizationId, actorUserId, action, targetType, targetId, correlationId, null);
    }
}
