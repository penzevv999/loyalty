package dev.loyalty.platform.loyalty.config;

import dev.loyalty.platform.loyalty.account.AccountStateReader;
import dev.loyalty.platform.loyalty.account.JdbcAccountStateReader;
import dev.loyalty.platform.loyalty.api.LoyaltyCommandService;
import dev.loyalty.platform.loyalty.application.JdbcLoyaltyCommandService;
import dev.loyalty.platform.loyalty.eligibility.JdbcLoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.gate.LoyaltyReadGate;
import dev.loyalty.platform.loyalty.points.JdbcPointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;
import dev.loyalty.platform.loyalty.stamps.StampPurchaseExecutor;
import dev.loyalty.platform.loyalty.program.JdbcSameModeProgramResolver;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.rules.ProgramRulesParser;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class LoyaltyConfiguration {

    @Bean
    ProgramRulesParser programRulesParser(ObjectMapper json) {
        return new ProgramRulesParser(json);
    }

    @Bean
    LoyaltyEligibilityReader loyaltyEligibilityReader(JdbcClient jdbc) {
        return new JdbcLoyaltyEligibilityReader(jdbc);
    }

    @Bean
    SameModeProgramResolver sameModeProgramResolver(JdbcClient jdbc, ProgramRulesParser rules) {
        return new JdbcSameModeProgramResolver(jdbc, rules);
    }

    @Bean
    LoyaltyReadGate loyaltyReadGate(LoyaltyEligibilityReader eligibility, SameModeProgramResolver programs) {
        return new LoyaltyReadGate(eligibility, programs);
    }

    @Bean
    PointsPurchaseExecutor pointsPurchaseExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            SameModeProgramResolver programs,
            OutboxWriter outbox,
            ObjectMapper json) {
        return new JdbcPointsPurchaseExecutor(transactions, jdbc, eligibility, programs, outbox, json);
    }

    @Bean
    AccountStateReader accountStateReader(
            PlatformTransactionManager transactions, JdbcClient jdbc, LoyaltyReadGate gate) {
        return new JdbcAccountStateReader(transactions, jdbc, gate);
    }

    @Bean
    LoyaltyCommandService loyaltyCommandService(
            PointsPurchaseExecutor points,
            StampPurchaseExecutor stamps,
            RewardRedemptionExecutor rewards,
            AccountStateReader accounts) {
        return new JdbcLoyaltyCommandService(points, stamps, rewards, accounts);
    }
}
