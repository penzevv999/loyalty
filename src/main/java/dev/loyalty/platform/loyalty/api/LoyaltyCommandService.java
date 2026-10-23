package dev.loyalty.platform.loyalty.api;

/**
 * In-process loyalty commands. PR-005 has no HTTP adapter.
 * {@code staffUserId} on each command is a lookup id, not an authentication proof.
 * 005-A does not provide an implementation: purchase, accrual and redemption stay in later steps,
 * and each of those write transactions must run eligibility again on the same connection.
 */
public interface LoyaltyCommandService {

    PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command);

    StampPurchaseResult recordStampPurchase(StampPurchaseCommand command);

    RewardRedemptionResult redeemRewards(RewardRedemptionCommand command);

    AccountState getAccountState(AccountStateQuery query);
}
