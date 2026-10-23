package dev.loyalty.platform.loyalty.config;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.stamps.JdbcRewardRedemptionExecutor;
import dev.loyalty.platform.loyalty.stamps.JdbcStampPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;
import dev.loyalty.platform.loyalty.stamps.StampPurchaseExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class StampsRewardsConfiguration {

    @Bean
    StampPurchaseExecutor stampPurchaseExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            SameModeProgramResolver programs,
            OutboxWriter outbox,
            ObjectMapper json) {
        return new JdbcStampPurchaseExecutor(transactions, jdbc, eligibility, programs, outbox, json);
    }

    @Bean
    RewardRedemptionExecutor rewardRedemptionExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            OutboxWriter outbox,
            ObjectMapper json) {
        return new JdbcRewardRedemptionExecutor(transactions, jdbc, eligibility, outbox, json);
    }
}
