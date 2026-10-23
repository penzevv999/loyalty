package dev.loyalty.platform.loyalty.idempotency;

public final class IdempotencyScopes {

    public static final String PURCHASE_POINTS = "PURCHASE_POINTS";
    public static final String PURCHASE_STAMPS = "PURCHASE_STAMPS";
    public static final String REWARD_ONLY = "REWARD_ONLY";
    public static final String EXPIRE_LOT = "EXPIRE_LOT";

    private IdempotencyScopes() {
    }
}
