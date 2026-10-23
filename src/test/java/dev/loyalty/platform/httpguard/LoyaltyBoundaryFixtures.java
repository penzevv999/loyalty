package dev.loyalty.platform.httpguard;

import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;

/**
 * Test-only types. They are not Spring components and are not registered in the application context.
 * They live outside {@code dev.loyalty.platform.loyalty} so a package-prefix scan cannot mistake the
 * controller itself for a loyalty command.
 */
public final class LoyaltyBoundaryFixtures {

    private LoyaltyBoundaryFixtures() {
    }

    public static final class PurchaseBridge {
        @SuppressWarnings("unused")
        private final PointsPurchaseExecutor purchases;

        public PurchaseBridge(PointsPurchaseExecutor purchases) {
            this.purchases = purchases;
        }
    }

    public static final class IndirectPurchaseController {
        @SuppressWarnings("unused")
        private final PurchaseBridge bridge;

        public IndirectPurchaseController(PurchaseBridge bridge) {
            this.bridge = bridge;
        }
    }

    public static final class RedemptionBridge {
        @SuppressWarnings("unused")
        private final RewardRedemptionExecutor rewards;

        public RedemptionBridge(RewardRedemptionExecutor rewards) {
            this.rewards = rewards;
        }
    }

    public static final class IndirectRedemptionController {
        @SuppressWarnings("unused")
        private final RedemptionBridge bridge;

        public IndirectRedemptionController(RedemptionBridge bridge) {
            this.bridge = bridge;
        }
    }

    public interface PurchasePort {
    }

    public static final class PortAdapter implements PurchasePort {
        @SuppressWarnings("unused")
        private final PointsPurchaseExecutor purchases;

        public PortAdapter(PointsPurchaseExecutor purchases) {
            this.purchases = purchases;
        }
    }

    public static final class PortController {
        @SuppressWarnings("unused")
        private final PurchasePort port;

        public PortController(PurchasePort port) {
            this.port = port;
        }
    }
}
