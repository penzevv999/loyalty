package dev.loyalty.platform.loyalty.config;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class LoyaltyTransactions {

    private LoyaltyTransactions() {
    }

    /**
     * Settings for the single caller transaction. 005-A tests use this directly.
     * It does not perform authorization, and its result must not be reused as a grant.
     */
    public static TransactionTemplate callerWriteTransaction(PlatformTransactionManager transactions) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setReadOnly(false);
        return template;
    }
}
