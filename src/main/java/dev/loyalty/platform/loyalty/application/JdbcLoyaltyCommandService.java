package dev.loyalty.platform.loyalty.application;

import dev.loyalty.platform.loyalty.account.AccountStateReader;
import dev.loyalty.platform.loyalty.api.AccountState;
import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.LoyaltyCommandService;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionResult;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;
import dev.loyalty.platform.loyalty.stamps.StampPurchaseExecutor;

public final class JdbcLoyaltyCommandService implements LoyaltyCommandService {

    private final PointsPurchaseExecutor points;
    private final StampPurchaseExecutor stamps;
    private final RewardRedemptionExecutor rewards;
    private final AccountStateReader accounts;

    public JdbcLoyaltyCommandService(
            PointsPurchaseExecutor points,
            StampPurchaseExecutor stamps,
            RewardRedemptionExecutor rewards,
            AccountStateReader accounts) {
        this.points = points;
        this.stamps = stamps;
        this.rewards = rewards;
        this.accounts = accounts;
    }

    @Override
    public PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command) {
        return points.recordPointsPurchase(command);
    }

    @Override
    public StampPurchaseResult recordStampPurchase(StampPurchaseCommand command) {
        return stamps.recordStampPurchase(command);
    }

    @Override
    public RewardRedemptionResult redeemRewards(RewardRedemptionCommand command) {
        return rewards.redeemRewards(command);
    }

    @Override
    public AccountState getAccountState(AccountStateQuery query) {
        return accounts.getAccountState(query);
    }
}
