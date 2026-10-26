package dev.loyalty.platform.webcard;

import java.util.UUID;

public record CustomerCardSubject(UUID organizationId, UUID membershipId) {
}
