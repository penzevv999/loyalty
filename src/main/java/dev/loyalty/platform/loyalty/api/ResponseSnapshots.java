package dev.loyalty.platform.loyalty.api;

import tools.jackson.databind.JsonNode;

final class ResponseSnapshots {

    private ResponseSnapshots() {
    }

    static JsonNode copy(JsonNode node) {
        return node == null ? null : node.deepCopy();
    }
}
