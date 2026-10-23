package dev.loyalty.platform.loyalty.gate;

import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.idempotency.LoyaltyCommandSyntax;
import dev.loyalty.platform.loyalty.program.ResolvedProgram;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.tx.CallerTransaction;

/**
 * Syntax, V2 eligibility, same-mode rules and the canonical request hash.
 * Does not insert loyalty rows, does not append Outbox events, and does not open its own transaction.
 */
public final class LoyaltyReadGate {

    private final LoyaltyEligibilityReader eligibility;
    private final SameModeProgramResolver programs;

    public LoyaltyReadGate(LoyaltyEligibilityReader eligibility, SameModeProgramResolver programs) {
        this.eligibility = eligibility;
        this.programs = programs;
    }

    public CommandInspection inspect(PointsPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        CallerTransaction.requireWrite();
        eligibility.assertEligible(
                command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        ResolvedProgram program = programs.resolve(command.organizationId());
        requireMode(program, "POINTS");
        return new CommandInspection(program, IdempotencyScopes.PURCHASE_POINTS, CanonicalRequestHasher.hash(command));
    }

    public CommandInspection inspect(StampPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        CallerTransaction.requireWrite();
        eligibility.assertEligible(
                command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        ResolvedProgram program = programs.resolve(command.organizationId());
        requireMode(program, "STAMPS");
        return new CommandInspection(program, IdempotencyScopes.PURCHASE_STAMPS, CanonicalRequestHasher.hash(command));
    }

    public CommandInspection inspect(RewardRedemptionCommand command) {
        LoyaltyCommandSyntax.check(command);
        CallerTransaction.requireWrite();
        eligibility.assertEligible(
                command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        ResolvedProgram program = programs.resolve(command.organizationId());
        requireMode(program, "STAMPS");
        return new CommandInspection(program, IdempotencyScopes.REWARD_ONLY, CanonicalRequestHasher.hash(command));
    }

    public ResolvedProgram inspect(AccountStateQuery query) {
        LoyaltyCommandSyntax.check(query);
        CallerTransaction.requireWrite();
        eligibility.assertEligible(
                query.organizationId(), query.locationId(), query.membershipId(), query.staffUserId());
        ResolvedProgram program = programs.resolve(query.organizationId());
        requireMode(program, query.assetType());
        return program;
    }

    private static void requireMode(ResolvedProgram program, String expected) {
        if (!expected.equals(program.programType())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        }
    }
}
