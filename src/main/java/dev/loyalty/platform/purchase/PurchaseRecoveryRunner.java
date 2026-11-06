package dev.loyalty.platform.purchase;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Repairs authorizations whose Loyalty Core purchase already committed.
 * The feature flag does not gate this: recovery must not create a new purchase.
 */
@Component
public class PurchaseRecoveryRunner implements ApplicationRunner {

    private final ManualPurchaseService purchases;

    public PurchaseRecoveryRunner(ManualPurchaseService purchases) {
        this.purchases = purchases;
    }

    @Override
    public void run(ApplicationArguments args) {
        purchases.reconcileOutstanding();
    }
}
