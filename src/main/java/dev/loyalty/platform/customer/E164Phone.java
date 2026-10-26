package dev.loyalty.platform.customer;

import java.util.Optional;

public final class E164Phone {

    private E164Phone() {
    }

    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String compact = raw.replace(" ", "").replace("-", "").replace("(", "").replace(")", "");
        if (!compact.matches("\\+[1-9][0-9]{7,14}")) {
            return Optional.empty();
        }
        return Optional.of(compact);
    }
}
