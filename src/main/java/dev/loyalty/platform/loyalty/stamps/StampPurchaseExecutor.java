package dev.loyalty.platform.loyalty.stamps;

import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;

public interface StampPurchaseExecutor {

    StampPurchaseResult recordStampPurchase(StampPurchaseCommand command);
}
