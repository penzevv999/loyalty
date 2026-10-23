package dev.loyalty.platform.loyalty.account;

import java.util.Optional;
import java.util.UUID;

import dev.loyalty.platform.loyalty.api.AccountState;
import dev.loyalty.platform.loyalty.api.AccountStateQuery;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.gate.LoyaltyReadGate;
import dev.loyalty.platform.loyalty.idempotency.LoyaltyCommandSyntax;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads the stored account projection. The transaction is writable so the existing
 * eligibility and program locks can take FOR SHARE; this reader issues only SELECT.
 */
public final class JdbcAccountStateReader implements AccountStateReader {

    private final TransactionTemplate transactions;
    private final JdbcClient jdbc;
    private final LoyaltyReadGate gate;

    public JdbcAccountStateReader(
            PlatformTransactionManager transactions, JdbcClient jdbc, LoyaltyReadGate gate) {
        this.transactions = LoyaltyTransactions.callerWriteTransaction(transactions);
        this.jdbc = jdbc;
        this.gate = gate;
    }

    @Override
    public AccountState getAccountState(AccountStateQuery query) {
        LoyaltyCommandSyntax.check(query);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Account state requires its own transaction and cannot join an ambient transaction");
        }
        return transactions.execute(status -> read(query));
    }

    private AccountState read(AccountStateQuery query) {
        gate.inspect(query);
        Optional<StoredAccount> stored = jdbc.sql("""
                select id, balance, version
                from loyalty.account
                where organization_id = :organizationId
                  and membership_id = :membershipId
                  and asset_type = :assetType
                """)
                .param("organizationId", query.organizationId())
                .param("membershipId", query.membershipId())
                .param("assetType", query.assetType())
                .query((rs, row) -> new StoredAccount(
                        rs.getObject("id", UUID.class),
                        rs.getLong("balance"),
                        rs.getLong("version")))
                .optional();
        if (stored.isEmpty()) {
            return new AccountState(
                    query.organizationId(), query.membershipId(), query.assetType(), null, 0L, 0L);
        }
        StoredAccount account = stored.get();
        return new AccountState(
                query.organizationId(),
                query.membershipId(),
                query.assetType(),
                account.id(),
                account.balance(),
                account.version());
    }

    private record StoredAccount(UUID id, long balance, long version) {
    }
}
