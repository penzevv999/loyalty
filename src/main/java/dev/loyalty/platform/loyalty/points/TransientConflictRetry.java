package dev.loyalty.platform.loyalty.points;

import java.sql.SQLException;
import java.util.function.Supplier;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;

public final class TransientConflictRetry {

    private final Sleeper sleeper;
    private final int maxAttempts;

    public TransientConflictRetry(Sleeper sleeper, int maxAttempts) {
        this.sleeper = sleeper;
        this.maxAttempts = maxAttempts;
    }

    public static TransientConflictRetry commandRetries() {
        return new TransientConflictRetry(attempt -> {
            try {
                Thread.sleep(10L * attempt);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new LoyaltyFailure(LoyaltyErrorCode.TRANSIENT_CONFLICT);
            }
        }, 3);
    }

    public <T> T execute(Supplier<T> action) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                if (!isTransient(ex) || attempt == maxAttempts) {
                    if (isTransient(ex)) {
                        throw new LoyaltyFailure(LoyaltyErrorCode.TRANSIENT_CONFLICT);
                    }
                    throw ex;
                }
                last = ex;
                sleeper.pause(attempt);
            }
        }
        throw last == null ? new LoyaltyFailure(LoyaltyErrorCode.TRANSIENT_CONFLICT) : last;
    }

    static boolean isTransient(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if ("40P01".equals(state) || "40001".equals(state)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    @FunctionalInterface
    public interface Sleeper {
        void pause(int attempt);
    }
}
