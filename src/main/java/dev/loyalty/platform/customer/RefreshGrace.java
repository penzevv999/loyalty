package dev.loyalty.platform.customer;

import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
public class RefreshGrace {

    private final ConcurrentHashMap<String, Held> tokens = new ConcurrentHashMap<>();

    public void remember(byte[] oldHash, String token, Instant until) {
        tokens.put(hex(oldHash), new Held(token, until));
    }

    public void forget(byte[] oldHash, String token) {
        tokens.remove(hex(oldHash), new Held(token, Instant.EPOCH));
    }

    public void discard(byte[] hash) {
        if (hash != null) {
            tokens.remove(hex(hash));
        }
    }

    public String token(byte[] oldHash, Instant now) {
        String key = hex(oldHash);
        Held held = tokens.get(key);
        if (held == null || !now.isBefore(held.until())) {
            tokens.remove(key);
            return null;
        }
        return held.token();
    }

    private static String hex(byte[] hash) {
        return HexFormat.of().formatHex(hash);
    }

    private record Held(String token, Instant until) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Held held && token.equals(held.token);
        }

        @Override
        public int hashCode() {
            return token.hashCode();
        }
    }
}
