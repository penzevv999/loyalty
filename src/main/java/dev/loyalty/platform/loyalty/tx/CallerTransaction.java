package dev.loyalty.platform.loyalty.tx;

import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class CallerTransaction {

    private CallerTransaction() {
    }

    public static void requireWrite() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Loyalty reads require the caller write transaction");
        }
    }
}
