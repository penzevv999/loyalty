package dev.loyalty.platform.identity.application;

import java.util.UUID;

public record StaffPrincipal(UUID staffUserId, UUID sessionId) {
}
