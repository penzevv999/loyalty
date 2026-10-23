package dev.loyalty.platform.identity.membercontext;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
public class IdentityMemberContextConfiguration {

    @Bean
    HolderProofVerifier holderProofVerifier() {
        return new FailClosedHolderProofVerifier();
    }

    @Bean
    MemberContextIssuer memberContextIssuer(
            JdbcClient jdbc, PlatformTransactionManager transactions, HolderProofVerifier verifier) {
        return new MemberContextIssuer(jdbc, transactions, verifier);
    }
}
