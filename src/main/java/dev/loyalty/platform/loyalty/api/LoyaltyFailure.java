package dev.loyalty.platform.loyalty.api;

public final class LoyaltyFailure extends RuntimeException {

    private final LoyaltyErrorCode code;

    public LoyaltyFailure(LoyaltyErrorCode code) {
        super(code.name());
        this.code = code;
    }

    public LoyaltyErrorCode code() {
        return code;
    }
}
