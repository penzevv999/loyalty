package dev.loyalty.platform.loyalty.application;

import java.time.Instant;
import java.util.UUID;

import dev.loyalty.platform.loyalty.api.AccountState;
import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionResult;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;
import dev.loyalty.platform.loyalty.stamps.StampPurchaseExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcLoyaltyCommandServiceTest {

    @Test
    void mutationCommandsDelegateToTheAcceptedExecutorsWithoutAFacadeTransaction() throws Exception {
        assertThat(JdbcLoyaltyCommandService.class.getDeclaredAnnotations())
                .noneMatch(annotation -> annotation.annotationType().getSimpleName().equals("Transactional"));
        assertThat(JdbcLoyaltyCommandService.class
                .getDeclaredMethod("recordPointsPurchase", PointsPurchaseCommand.class)
                .getDeclaredAnnotations()).isEmpty();
        assertThat(JdbcLoyaltyCommandService.class
                .getDeclaredMethod("recordStampPurchase", StampPurchaseCommand.class)
                .getDeclaredAnnotations()).isEmpty();
        assertThat(JdbcLoyaltyCommandService.class
                .getDeclaredMethod("redeemRewards", RewardRedemptionCommand.class)
                .getDeclaredAnnotations()).isEmpty();

        RecordingPoints points = new RecordingPoints();
        RecordingStamps stamps = new RecordingStamps();
        RecordingRewards rewards = new RecordingRewards();
        AccountState state = new AccountState(UUID.randomUUID(), UUID.randomUUID(), "POINTS", null, 0L, 0L);
        AccountStateQuery query = new AccountStateQuery(
                state.organizationId(), UUID.randomUUID(), state.membershipId(), UUID.randomUUID(), "POINTS");
        JdbcLoyaltyCommandService service = new JdbcLoyaltyCommandService(
                points, stamps, rewards, received -> {
                    assertThat(received).isSameAs(query);
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return state;
                });

        PointsPurchaseCommand purchase = pointsCommand();
        StampPurchaseCommand stampPurchase = new StampPurchaseCommand(
                purchase.organizationId(), purchase.locationId(), purchase.membershipId(),
                purchase.staffUserId(), "stamp", 1_000L, 1);
        RewardRedemptionCommand redemption = new RewardRedemptionCommand(
                purchase.organizationId(), purchase.locationId(), purchase.membershipId(),
                purchase.staffUserId(), "reward", java.util.List.of(UUID.randomUUID()));

        assertThat(service.recordPointsPurchase(purchase)).isSameAs(points.result);
        assertThat(points.command).isSameAs(purchase);
        assertThat(service.recordStampPurchase(stampPurchase)).isSameAs(stamps.result);
        assertThat(stamps.command).isSameAs(stampPurchase);
        assertThat(service.redeemRewards(redemption)).isSameAs(rewards.result);
        assertThat(rewards.command).isSameAs(redemption);
        assertThat(service.getAccountState(query)).isSameAs(state);
        assertThat(points.calls).isEqualTo(1);
        assertThat(stamps.calls).isEqualTo(1);
        assertThat(rewards.calls).isEqualTo(1);
    }

    private static PointsPurchaseCommand pointsCommand() {
        return new PointsPurchaseCommand(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "key", 1_000L, 0L);
    }

    private static final class RecordingPoints implements PointsPurchaseExecutor {
        private final PointsPurchaseResult result = new PointsPurchaseResult(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                Instant.EPOCH, UUID.randomUUID(), 1L, 0L, 0L, 0L, 0L, 0L, null);
        private PointsPurchaseCommand command;
        private int calls;

        @Override
        public PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            this.command = command;
            calls++;
            return result;
        }
    }

    private static final class RecordingStamps implements StampPurchaseExecutor {
        private final StampPurchaseResult result = new StampPurchaseResult(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                Instant.EPOCH, UUID.randomUUID(), 1L, 0L, 0L, 0, java.util.List.of(),
                null, null, null, null);
        private StampPurchaseCommand command;
        private int calls;

        @Override
        public StampPurchaseResult recordStampPurchase(StampPurchaseCommand command) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            this.command = command;
            calls++;
            return result;
        }
    }

    private static final class RecordingRewards implements RewardRedemptionExecutor {
        private final RewardRedemptionResult result = new RewardRedemptionResult(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH,
                UUID.randomUUID(), 1L, 0L, java.util.List.of(), null);
        private RewardRedemptionCommand command;
        private int calls;

        @Override
        public RewardRedemptionResult redeemRewards(RewardRedemptionCommand command) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            this.command = command;
            calls++;
            return result;
        }
    }
}
