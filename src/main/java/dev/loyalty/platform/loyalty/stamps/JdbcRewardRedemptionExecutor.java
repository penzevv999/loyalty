package dev.loyalty.platform.loyalty.stamps;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.RewardRedemptionCommand;
import dev.loyalty.platform.loyalty.api.RewardRedemptionResult;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.idempotency.LoyaltyCommandSyntax;
import dev.loyalty.platform.loyalty.points.TransientConflictRetry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public final class JdbcRewardRedemptionExecutor implements RewardRedemptionExecutor {

    private final TransactionTemplate transactions;
    private final JdbcClient jdbc;
    private final LoyaltyEligibilityReader eligibility;
    private final OutboxWriter outbox;
    private final ObjectMapper json;
    private final TransientConflictRetry retry;

    public JdbcRewardRedemptionExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            OutboxWriter outbox,
            ObjectMapper json) {
        this(transactions, jdbc, eligibility, outbox, json, TransientConflictRetry.commandRetries());
    }

    JdbcRewardRedemptionExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            OutboxWriter outbox,
            ObjectMapper json,
            TransientConflictRetry retry) {
        this.transactions = LoyaltyTransactions.callerWriteTransaction(transactions);
        this.jdbc = jdbc;
        this.eligibility = eligibility;
        this.outbox = outbox;
        this.json = json;
        this.retry = retry;
    }

    @Override
    public RewardRedemptionResult redeemRewards(RewardRedemptionCommand command) {
        LoyaltyCommandSyntax.check(command);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Reward redemption requires its own transaction and cannot join an ambient transaction");
        }
        return retry.execute(() -> transactions.execute(status -> redeem(command)));
    }

    private RewardRedemptionResult redeem(RewardRedemptionCommand command) {
        limitAttempt();
        eligibility.assertEligible(
                command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        byte[] hash = CanonicalRequestHasher.hash(command);
        Reservation reservation = reserve(command, hash);
        if (reservation instanceof Reservation.Replay replay) {
            return replay.result();
        }
        UUID operationId = ((Reservation.Reserved) reservation).operationId();
        SameModeHistoryGuard.rejectMixedHistory(jdbc, command.organizationId());
        Account account = lockAccount(command.organizationId(), command.membershipId());
        List<Cycle> cycles = lockCycles(command.organizationId(), account.id());
        StampCycleGuard.requireConsistent(account.balance(), cycles);
        List<UUID> ordered = new ArrayList<>(command.rewardIds());
        ordered.sort(Comparator.naturalOrder());
        List<LockedReward> rewards = new ArrayList<>();
        for (UUID rewardId : ordered) {
            rewards.add(lockReward(command, account, rewardId));
        }
        long sequence = account.version();
        for (LockedReward reward : rewards) {
            markRedeemed(command.organizationId(), reward.id(), operationId);
            sequence++;
            insertRedeem(command, operationId, account.id(), reward, sequence);
        }
        Account current = reload(command.organizationId(), command.membershipId());
        if (current.balance() != account.balance() || current.version() != sequence) {
            throw new IllegalStateException("reward redemption changed the stamp balance or skipped a sequence");
        }
        return complete(command, operationId, current, ordered);
    }

    private void limitAttempt() {
        jdbc.sql("select set_config('lock_timeout', '2000ms', true)").query(String.class).single();
        jdbc.sql("select set_config('statement_timeout', '10000ms', true)").query(String.class).single();
    }

    private Reservation reserve(RewardRedemptionCommand command, byte[] hash) {
        UUID operationId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                insert into loyalty.operation (
                    id, organization_id, membership_id, location_id, actor_user_id,
                    kind, status, idempotency_scope, idempotency_key, request_hash
                ) values (
                    :id, :organizationId, :membershipId, :locationId, :actorUserId,
                    'REWARD_ONLY', 'PENDING', :scope, :idempotencyKey, :requestHash
                )
                on conflict (organization_id, idempotency_scope, idempotency_key)
                where idempotency_key is not null
                do nothing
                """)
                .param("id", operationId)
                .param("organizationId", command.organizationId())
                .param("membershipId", command.membershipId())
                .param("locationId", command.locationId())
                .param("actorUserId", command.staffUserId())
                .param("scope", IdempotencyScopes.REWARD_ONLY)
                .param("idempotencyKey", command.idempotencyKey())
                .param("requestHash", hash)
                .update();
        if (inserted == 1) {
            return new Reservation.Reserved(operationId);
        }
        Existing existing = jdbc.sql("""
                select id, status, request_hash, response_snapshot::text as snapshot
                from loyalty.operation
                where organization_id = :organizationId
                  and idempotency_scope = :scope
                  and idempotency_key = :idempotencyKey
                """)
                .param("organizationId", command.organizationId())
                .param("scope", IdempotencyScopes.REWARD_ONLY)
                .param("idempotencyKey", command.idempotencyKey())
                .query((rs, row) -> new Existing(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getBytes("request_hash"),
                        rs.getString("snapshot")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("idempotency row disappeared"));
        if (!MessageDigest.isEqual(hash, existing.requestHash())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (!"COMPLETED".equals(existing.status()) || existing.snapshot() == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.RETRY_IN_PROGRESS);
        }
        return new Reservation.Replay(fromSnapshot(existing.snapshot()));
    }

    private Account lockAccount(UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select id, balance, version
                from loyalty.account
                where organization_id = :organizationId
                  and membership_id = :membershipId
                  and asset_type = 'STAMPS'
                for update
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .query((rs, row) -> new Account(
                        rs.getObject("id", UUID.class),
                        rs.getLong("balance"),
                        rs.getLong("version")))
                .optional()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.REWARD_NOT_AVAILABLE));
    }

    private List<Cycle> lockCycles(UUID organizationId, UUID accountId) {
        return jdbc.sql("""
                select id, program_version_id, ordinal, threshold, progress, status
                from loyalty.stamp_cycle
                where organization_id = :organizationId
                  and account_id = :accountId
                order by ordinal, id
                for update
                """)
                .param("organizationId", organizationId)
                .param("accountId", accountId)
                .query((rs, row) -> new Cycle(
                        rs.getObject("id", UUID.class),
                        rs.getObject("program_version_id", UUID.class),
                        rs.getLong("ordinal"),
                        rs.getInt("threshold"),
                        rs.getLong("progress"),
                        rs.getString("status")))
                .list();
    }

    private LockedReward lockReward(RewardRedemptionCommand command, Account account, UUID rewardId) {
        LockedReward reward = jdbc.sql("""
                select id, account_id, membership_id, stamp_cycle_id, issued_operation_id, status
                from loyalty.reward
                where organization_id = :organizationId
                  and id = :id
                for update
                """)
                .param("organizationId", command.organizationId())
                .param("id", rewardId)
                .query((rs, row) -> new LockedReward(
                        rs.getObject("id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("stamp_cycle_id", UUID.class),
                        rs.getObject("issued_operation_id", UUID.class),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.REWARD_NOT_AVAILABLE));
        if (!account.id().equals(reward.accountId())
                || !command.membershipId().equals(reward.membershipId())
                || !"AVAILABLE".equals(reward.status())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        }
        CycleLink cycle = jdbc.sql("""
                select id, account_id, membership_id, status
                from loyalty.stamp_cycle
                where organization_id = :organizationId
                  and id = :id
                """)
                .param("organizationId", command.organizationId())
                .param("id", reward.cycleId())
                .query((rs, row) -> new CycleLink(
                        rs.getObject("account_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED));
        if (!account.id().equals(cycle.accountId())
                || !command.membershipId().equals(cycle.membershipId())
                || !"COMPLETED".equals(cycle.status())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        }
        Issued issued = jdbc.sql("""
                select kind, status, membership_id
                from loyalty.operation
                where organization_id = :organizationId
                  and id = :id
                """)
                .param("organizationId", command.organizationId())
                .param("id", reward.issuedOperationId())
                .query((rs, row) -> new Issued(
                        rs.getString("kind"),
                        rs.getString("status"),
                        rs.getObject("membership_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED));
        if (!"PURCHASE".equals(issued.kind())
                || !"COMPLETED".equals(issued.status())
                || !command.membershipId().equals(issued.membershipId())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        }
        return reward;
    }

    private void markRedeemed(UUID organizationId, UUID rewardId, UUID operationId) {
        int updated = jdbc.sql("""
                update loyalty.reward
                set status = 'REDEEMED', redeemed_operation_id = :operationId
                where organization_id = :organizationId
                  and id = :id
                  and status = 'AVAILABLE'
                """)
                .param("operationId", operationId)
                .param("organizationId", organizationId)
                .param("id", rewardId)
                .update();
        if (updated != 1) {
            throw new LoyaltyFailure(LoyaltyErrorCode.REWARD_NOT_AVAILABLE);
        }
    }

    private void insertRedeem(
            RewardRedemptionCommand command, UUID operationId, UUID accountId,
            LockedReward reward, long sequence) {
        jdbc.sql("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, stamp_cycle_id, reward_id, account_sequence
                ) values (
                    :organizationId, :membershipId, :operationId, :accountId, 'REWARD_REDEEM',
                    1, 0, :cycleId, :rewardId, :sequence
                )
                """)
                .param("organizationId", command.organizationId())
                .param("membershipId", command.membershipId())
                .param("operationId", operationId)
                .param("accountId", accountId)
                .param("cycleId", reward.cycleId())
                .param("rewardId", reward.id())
                .param("sequence", sequence)
                .update();
    }

    private RewardRedemptionResult complete(
            RewardRedemptionCommand command, UUID operationId, Account account, List<UUID> redeemedIds) {
        OffsetDateTime committedAt = clock();
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("operationId", operationId.toString());
        snapshot.put("organizationId", command.organizationId().toString());
        snapshot.put("membershipId", command.membershipId().toString());
        snapshot.put("committedAt", committedAt.toInstant().toString());
        snapshot.put("accountId", account.id().toString());
        snapshot.put("accountVersion", account.version());
        snapshot.put("balance", account.balance());
        ArrayNode rewards = snapshot.putArray("redeemedRewardIds");
        for (UUID rewardId : redeemedIds) {
            rewards.add(rewardId.toString());
        }
        int updated = jdbc.sql("""
                update loyalty.operation
                set status = 'COMPLETED',
                    committed_at = :committedAt,
                    response_snapshot = cast(:snapshot as jsonb)
                where id = :id
                  and organization_id = :organizationId
                  and status = 'PENDING'
                """)
                .param("committedAt", committedAt)
                .param("snapshot", json.writeValueAsString(snapshot))
                .param("id", operationId)
                .param("organizationId", command.organizationId())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("reward redemption operation was not pending");
        }
        ObjectNode payload = json.createObjectNode();
        payload.put("organizationId", command.organizationId().toString());
        payload.put("membershipId", command.membershipId().toString());
        payload.put("operationId", operationId.toString());
        payload.put("kind", "REWARD_ONLY");
        payload.put("accountId", account.id().toString());
        payload.put("assetType", "STAMPS");
        payload.put("accountVersion", account.version());
        payload.put("balance", account.balance());
        payload.putNull("grossKopeks");
        payload.put("stampsEarned", 0);
        ArrayNode eventRewards = payload.putArray("rewardIds");
        for (UUID rewardId : redeemedIds) {
            eventRewards.add(rewardId.toString());
        }
        UUID eventId = UUID.nameUUIDFromBytes(
                ("loyalty:event:v1:" + operationId).getBytes(StandardCharsets.UTF_8));
        outbox.append(new OutboxEventDraft(
                eventId,
                command.organizationId(),
                "loyalty",
                "loyalty.operation",
                operationId,
                "loyalty.operation.completed",
                1,
                payload,
                operationId));
        String stored = jdbc.sql("""
                select response_snapshot::text
                from loyalty.operation
                where id = :id
                """)
                .param("id", operationId)
                .query(String.class)
                .single();
        return fromSnapshot(stored);
    }

    private Account reload(UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select id, balance, version
                from loyalty.account
                where organization_id = :organizationId
                  and membership_id = :membershipId
                  and asset_type = 'STAMPS'
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .query((rs, row) -> new Account(
                        rs.getObject("id", UUID.class),
                        rs.getLong("balance"),
                        rs.getLong("version")))
                .single();
    }

    private OffsetDateTime clock() {
        return jdbc.sql("select clock_timestamp()")
                .query((rs, row) -> rs.getObject(1, OffsetDateTime.class))
                .single();
    }

    private RewardRedemptionResult fromSnapshot(String stored) {
        JsonNode node = json.readTree(stored);
        List<UUID> ids = new ArrayList<>();
        JsonNode rewards = node.get("redeemedRewardIds");
        for (int index = 0; index < rewards.size(); index++) {
            ids.add(UUID.fromString(rewards.get(index).stringValue()));
        }
        return new RewardRedemptionResult(
                UUID.fromString(node.get("operationId").stringValue()),
                UUID.fromString(node.get("organizationId").stringValue()),
                UUID.fromString(node.get("membershipId").stringValue()),
                Instant.parse(node.get("committedAt").stringValue()),
                UUID.fromString(node.get("accountId").stringValue()),
                node.get("accountVersion").longValue(),
                node.get("balance").longValue(),
                ids,
                node);
    }

    private sealed interface Reservation {
        record Replay(RewardRedemptionResult result) implements Reservation {
        }

        record Reserved(UUID operationId) implements Reservation {
        }
    }

    private record Existing(UUID id, String status, byte[] requestHash, String snapshot) {
    }

    private record Account(UUID id, long balance, long version) {
    }

    private record LockedReward(
            UUID id, UUID accountId, UUID membershipId, UUID cycleId, UUID issuedOperationId, String status) {
    }

    private record CycleLink(UUID accountId, UUID membershipId, String status) {
    }

    private record Issued(String kind, String status, UUID membershipId) {
    }
}
