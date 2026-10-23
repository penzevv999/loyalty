package dev.loyalty.platform.loyalty.stamps;

import java.util.UUID;

record Cycle(UUID id, UUID programVersionId, long ordinal, int threshold, long progress, String status) {
}
