package dev.loyalty.platform.loyalty.idempotency;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;

public final class IdempotencyKey {

    public static final int MIN_LENGTH = 1;
    public static final int MAX_LENGTH = 128;

    private IdempotencyKey() {
    }

    public static void check(String key) {
        if (key == null || key.length() < MIN_LENGTH || key.length() > MAX_LENGTH) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_IDEMPOTENCY_KEY);
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_IDEMPOTENCY_KEY);
            }
        }
    }
}
