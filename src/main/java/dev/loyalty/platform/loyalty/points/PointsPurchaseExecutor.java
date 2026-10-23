package dev.loyalty.platform.loyalty.points;

import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;

public interface PointsPurchaseExecutor {

    PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command);
}
