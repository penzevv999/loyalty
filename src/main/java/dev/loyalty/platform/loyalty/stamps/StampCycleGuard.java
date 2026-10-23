package dev.loyalty.platform.loyalty.stamps;

import java.util.List;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;

final class StampCycleGuard {

    private StampCycleGuard() {
    }

    static void requireConsistent(long balance, List<Cycle> cycles) {
        boolean debt = balance < 0;
        boolean reopened = false;
        int active = 0;
        Cycle open = null;
        for (Cycle cycle : cycles) {
            if (cycle.progress() < 0) {
                debt = true;
            }
            if ("REOPENED".equals(cycle.status())) {
                reopened = true;
            }
            if ("OPEN".equals(cycle.status())) {
                active++;
                open = cycle;
            }
            if ("COMPLETED".equals(cycle.status()) && cycle.progress() != cycle.threshold()) {
                throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
            }
        }
        if (debt) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_DEBT_NOT_SUPPORTED);
        }
        if (reopened) {
            throw new LoyaltyFailure(LoyaltyErrorCode.HISTORICAL_CYCLE_REOPEN_UNSUPPORTED);
        }
        if (active > 1) {
            throw new LoyaltyFailure(LoyaltyErrorCode.MULTIPLE_ACTIVE_STAMP_CYCLES);
        }
        if (open == null) {
            if (balance != 0) {
                throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
            }
            return;
        }
        if (open.progress() < 0 || open.progress() >= open.threshold() || balance != open.progress()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        }
    }
}
