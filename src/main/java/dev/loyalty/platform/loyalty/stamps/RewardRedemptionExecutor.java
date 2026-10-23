package dev.loyalty.platform.loyalty.stamps;

import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionResult;

public interface RewardRedemptionExecutor {

    RewardRedemptionResult redeemRewards(RewardRedemptionCommand command);
}
