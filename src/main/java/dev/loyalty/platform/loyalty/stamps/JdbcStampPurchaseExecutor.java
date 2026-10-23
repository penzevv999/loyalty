package dev.loyalty.platform.loyalty.stamps;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseResult;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.idempotency.LoyaltyCommandSyntax;
import dev.loyalty.platform.loyalty.points.TransientConflictRetry;
import dev.loyalty.platform.loyalty.program.ResolvedProgram;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.rules.StampRules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public final class JdbcStampPurchaseExecutor implements StampPurchaseExecutor {

    private final TransactionTemplate transactions;
    private final JdbcClient jdbc;
    private final LoyaltyEligibilityReader eligibility;
    private final SameModeProgramResolver programs;
    private final OutboxWriter outbox;
    private final ObjectMapper json;
    private final TransientConflictRetry retry;

    public JdbcStampPurchaseExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            SameModeProgramResolver programs,
            OutboxWriter outbox,
            ObjectMapper json) {
        this(transactions, jdbc, eligibility, programs, outbox, json, TransientConflictRetry.commandRetries());
    }

    JdbcStampPurchaseExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            SameModeProgramResolver programs,
            OutboxWriter outbox,
            ObjectMapper json,
            TransientConflictRetry retry) {
        this.transactions = LoyaltyTransactions.callerWriteTransaction(transactions);
        this.jdbc = jdbc;
        this.eligibility = eligibility;
        this.programs = programs;
        this.outbox = outbox;
        this.json = json;
        this.retry = retry;
    }

    @Override
    public StampPurchaseResult recordStampPurchase(StampPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Stamp purchase requires its own transaction and cannot join an ambient transaction");
        }
        return retry.execute(() -> transactions.execute(status -> purchase(command)));
    }

    private StampPurchaseResult purchase(StampPurchaseCommand command) {
        limitAttempt();
        eligibility.assertEligible(
                command.organizationId(), command.locationId(), command.membershipId(), command.staffUserId());
        byte[] hash = CanonicalRequestHasher.hash(command);
        Reservation reservation = reserve(command, hash);
        if (reservation instanceof Reservation.Replay replay) {
            return replay.result();
        }
        UUID operationId = ((Reservation.Reserved) reservation).operationId();
        ResolvedProgram program = programs.resolve(command.organizationId());
        if (!"STAMPS".equals(program.programType()) || !(program.rules() instanceof StampRules rules)) {
            throw new LoyaltyFailure(LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        }
        Account account = lockAccount(command.organizationId(), command.membershipId());
        Allocation allocation = allocate(command, account, program, rules, operationId);
        Account current = reload(command.organizationId(), command.membershipId());
        if (current.version() != allocation.sequence()) {
            throw new IllegalStateException("account version diverged from ledger sequence");
        }
        OpenCycle open = openCycle(command.organizationId(), account.id());
        return complete(command, program.id(), operationId, current, open, allocation.rewardIds());
    }

    private void limitAttempt() {
        jdbc.sql("select set_config('lock_timeout', '2000ms', true)").query(String.class).single();
        jdbc.sql("select set_config('statement_timeout', '10000ms', true)").query(String.class).single();
    }

    private Reservation reserve(StampPurchaseCommand command, byte[] hash) {
        UUID operationId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                insert into loyalty.operation (
                    id, organization_id, membership_id, location_id, actor_user_id,
                    kind, status, gross_kopeks, idempotency_scope, idempotency_key, request_hash
                ) values (
                    :id, :organizationId, :membershipId, :locationId, :actorUserId,
                    'PURCHASE', 'PENDING', :grossKopeks, :scope, :idempotencyKey, :requestHash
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
                .param("grossKopeks", command.grossKopeks())
                .param("scope", IdempotencyScopes.PURCHASE_STAMPS)
                .param("idempotencyKey", command.idempotencyKey())
                .param("requestHash", hash)
                .update();
        if (inserted == 1) {
            return new Reservation.Reserved(operationId);
        }
        Existing existing = loadExisting(command.organizationId(), command.idempotencyKey());
        if (!MessageDigest.isEqual(hash, existing.requestHash())) {
            throw new LoyaltyFailure(LoyaltyErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (!"COMPLETED".equals(existing.status()) || existing.snapshot() == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.RETRY_IN_PROGRESS);
        }
        return new Reservation.Replay(fromSnapshot(existing.snapshot()));
    }

    private Existing loadExisting(UUID organizationId, String idempotencyKey) {
        return jdbc.sql("""
                select id, status, request_hash, response_snapshot::text as snapshot
                from loyalty.operation
                where organization_id = :organizationId
                  and idempotency_scope = :scope
                  and idempotency_key = :idempotencyKey
                """)
                .param("organizationId", organizationId)
                .param("scope", IdempotencyScopes.PURCHASE_STAMPS)
                .param("idempotencyKey", idempotencyKey)
                .query((rs, row) -> new Existing(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getBytes("request_hash"),
                        rs.getString("snapshot")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("idempotency row disappeared"));
    }

    private Account lockAccount(UUID organizationId, UUID membershipId) {
        jdbc.sql("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (:organizationId, :membershipId, 'STAMPS')
                on conflict (organization_id, membership_id, asset_type) do nothing
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .update();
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
                .orElseThrow(() -> new IllegalStateException("stamps account was not created"));
    }

    private Allocation allocate(
            StampPurchaseCommand command, Account account, ResolvedProgram program,
            StampRules rules, UUID operationId) {
        List<Cycle> cycles = lockCycles(command.organizationId(), account.id());
        StampCycleGuard.requireConsistent(account.balance(), cycles);
        long remaining = command.paidCoffeeUnits();
        long sequence = account.version();
        long maxOrdinal = 0;
        Cycle open = null;
        for (Cycle cycle : cycles) {
            maxOrdinal = Math.max(maxOrdinal, cycle.ordinal());
            if ("OPEN".equals(cycle.status())) {
                open = cycle;
            }
        }
        List<UUID> rewards = new ArrayList<>();
        while (remaining > 0) {
            if (open == null) {
                maxOrdinal++;
                open = insertCycle(
                        command, account.id(), program.id(), maxOrdinal, rules.threshold());
            }
            long room = open.threshold() - open.progress();
            if (room <= 0) {
                throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
            }
            long take = Math.min(room, remaining);
            sequence++;
            insertLedger(
                    command, operationId, account.id(), "STAMP_EARN",
                    take, take, open.id(), null, sequence);
            long progress = open.progress() + take;
            remaining -= take;
            if (progress == open.threshold()) {
                markCompleted(command.organizationId(), open.id(), open.threshold());
                UUID rewardId = insertReward(command, account.id(), open.id(), operationId);
                rewards.add(rewardId);
                sequence++;
                insertLedger(
                        command, operationId, account.id(), "STAMP_REWARD_CONSUME",
                        open.threshold(), -open.threshold(), open.id(), rewardId, sequence);
                sequence++;
                insertLedger(
                        command, operationId, account.id(), "REWARD_ISSUE",
                        0, 0, open.id(), rewardId, sequence);
                open = null;
            } else {
                updateProgress(command.organizationId(), open.id(), progress);
                open = new Cycle(
                        open.id(), open.programVersionId(), open.ordinal(), open.threshold(), progress, "OPEN");
            }
        }
        return new Allocation(sequence, List.copyOf(rewards));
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

    private Cycle insertCycle(
            StampPurchaseCommand command, UUID accountId, UUID programVersionId, long ordinal, int threshold) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into loyalty.stamp_cycle (
                    id, organization_id, account_id, membership_id, program_version_id,
                    ordinal, threshold, progress, status
                ) values (
                    :id, :organizationId, :accountId, :membershipId, :programVersionId,
                    :ordinal, :threshold, 0, 'OPEN'
                )
                """)
                .param("id", id)
                .param("organizationId", command.organizationId())
                .param("accountId", accountId)
                .param("membershipId", command.membershipId())
                .param("programVersionId", programVersionId)
                .param("ordinal", ordinal)
                .param("threshold", threshold)
                .update();
        return new Cycle(id, programVersionId, ordinal, threshold, 0, "OPEN");
    }

    private void updateProgress(UUID organizationId, UUID cycleId, long progress) {
        int updated = jdbc.sql("""
                update loyalty.stamp_cycle
                set progress = :progress
                where organization_id = :organizationId
                  and id = :id
                  and status = 'OPEN'
                """)
                .param("progress", progress)
                .param("organizationId", organizationId)
                .param("id", cycleId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("open stamp cycle was not updated");
        }
    }

    private void markCompleted(UUID organizationId, UUID cycleId, int threshold) {
        int updated = jdbc.sql("""
                update loyalty.stamp_cycle
                set progress = :progress, status = 'COMPLETED'
                where organization_id = :organizationId
                  and id = :id
                  and status = 'OPEN'
                """)
                .param("progress", threshold)
                .param("organizationId", organizationId)
                .param("id", cycleId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("stamp cycle was not completed");
        }
    }

    private UUID insertReward(StampPurchaseCommand command, UUID accountId, UUID cycleId, UUID operationId) {
        UUID rewardId = UUID.randomUUID();
        jdbc.sql("""
                insert into loyalty.reward (
                    id, organization_id, account_id, membership_id, stamp_cycle_id,
                    issued_operation_id, status
                ) values (
                    :id, :organizationId, :accountId, :membershipId, :cycleId,
                    :operationId, 'AVAILABLE'
                )
                """)
                .param("id", rewardId)
                .param("organizationId", command.organizationId())
                .param("accountId", accountId)
                .param("membershipId", command.membershipId())
                .param("cycleId", cycleId)
                .param("operationId", operationId)
                .update();
        return rewardId;
    }

    private void insertLedger(
            StampPurchaseCommand command, UUID operationId, UUID accountId, String entryType,
            long nominal, long accountDelta, UUID cycleId, UUID rewardId, long sequence) {
        jdbc.sql("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, stamp_cycle_id, reward_id, account_sequence
                ) values (
                    :organizationId, :membershipId, :operationId, :accountId, :entryType,
                    :nominal, :accountDelta, :cycleId, :rewardId, :sequence
                )
                """)
                .param("organizationId", command.organizationId())
                .param("membershipId", command.membershipId())
                .param("operationId", operationId)
                .param("accountId", accountId)
                .param("entryType", entryType)
                .param("nominal", nominal)
                .param("accountDelta", accountDelta)
                .param("cycleId", cycleId)
                .param("rewardId", rewardId)
                .param("sequence", sequence)
                .update();
    }

    private OpenCycle openCycle(UUID organizationId, UUID accountId) {
        List<OpenCycle> open = jdbc.sql("""
                select ordinal, progress, threshold
                from loyalty.stamp_cycle
                where organization_id = :organizationId
                  and account_id = :accountId
                  and status = 'OPEN'
                order by ordinal, id
                """)
                .param("organizationId", organizationId)
                .param("accountId", accountId)
                .query((rs, row) -> new OpenCycle(
                        rs.getLong("ordinal"),
                        rs.getLong("progress"),
                        rs.getInt("threshold")))
                .list();
        if (open.size() > 1) {
            throw new LoyaltyFailure(LoyaltyErrorCode.MULTIPLE_ACTIVE_STAMP_CYCLES);
        }
        return open.isEmpty() ? null : open.get(0);
    }

    private StampPurchaseResult complete(
            StampPurchaseCommand command, UUID programVersionId, UUID operationId,
            Account account, OpenCycle open, List<UUID> rewardIds) {
        OffsetDateTime committedAt = clock();
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("operationId", operationId.toString());
        snapshot.put("organizationId", command.organizationId().toString());
        snapshot.put("membershipId", command.membershipId().toString());
        snapshot.put("programVersionId", programVersionId.toString());
        snapshot.put("committedAt", committedAt.toInstant().toString());
        snapshot.put("accountId", account.id().toString());
        snapshot.put("accountVersion", account.version());
        snapshot.put("balance", account.balance());
        snapshot.put("grossKopeks", command.grossKopeks());
        snapshot.put("stampsEarned", command.paidCoffeeUnits());
        ArrayNode rewards = snapshot.putArray("issuedRewardIds");
        for (UUID rewardId : rewardIds) {
            rewards.add(rewardId.toString());
        }
        if (open == null) {
            snapshot.putNull("openCycleOrdinal");
            snapshot.putNull("openCycleProgress");
            snapshot.putNull("openCycleThreshold");
        } else {
            snapshot.put("openCycleOrdinal", open.ordinal());
            snapshot.put("openCycleProgress", open.progress());
            snapshot.put("openCycleThreshold", open.threshold());
        }
        int updated = jdbc.sql("""
                update loyalty.operation
                set status = 'COMPLETED',
                    committed_at = :committedAt,
                    response_snapshot = cast(:snapshot as jsonb),
                    program_version_id = :programVersionId,
                    cash_kopeks = :cashKopeks
                where id = :id
                  and organization_id = :organizationId
                  and status = 'PENDING'
                """)
                .param("committedAt", committedAt)
                .param("snapshot", json.writeValueAsString(snapshot))
                .param("programVersionId", programVersionId)
                .param("cashKopeks", command.grossKopeks())
                .param("id", operationId)
                .param("organizationId", command.organizationId())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("stamp purchase operation was not pending");
        }
        appendOutbox(command, operationId, account, rewardIds);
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

    private void appendOutbox(
            StampPurchaseCommand command, UUID operationId, Account account, List<UUID> rewardIds) {
        ObjectNode payload = json.createObjectNode();
        payload.put("organizationId", command.organizationId().toString());
        payload.put("membershipId", command.membershipId().toString());
        payload.put("operationId", operationId.toString());
        payload.put("kind", "PURCHASE");
        payload.put("accountId", account.id().toString());
        payload.put("assetType", "STAMPS");
        payload.put("accountVersion", account.version());
        payload.put("balance", account.balance());
        payload.put("grossKopeks", command.grossKopeks());
        payload.put("stampsEarned", command.paidCoffeeUnits());
        ArrayNode rewards = payload.putArray("rewardIds");
        for (UUID rewardId : rewardIds) {
            rewards.add(rewardId.toString());
        }
        append(command.organizationId(), operationId, payload);
    }

    private void append(UUID organizationId, UUID operationId, ObjectNode payload) {
        UUID eventId = UUID.nameUUIDFromBytes(
                ("loyalty:event:v1:" + operationId).getBytes(StandardCharsets.UTF_8));
        outbox.append(new OutboxEventDraft(
                eventId,
                organizationId,
                "loyalty",
                "loyalty.operation",
                operationId,
                "loyalty.operation.completed",
                1,
                payload,
                operationId));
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

    private StampPurchaseResult fromSnapshot(String stored) {
        JsonNode node = json.readTree(stored);
        return new StampPurchaseResult(
                UUID.fromString(node.get("operationId").stringValue()),
                UUID.fromString(node.get("organizationId").stringValue()),
                UUID.fromString(node.get("membershipId").stringValue()),
                UUID.fromString(node.get("programVersionId").stringValue()),
                Instant.parse(node.get("committedAt").stringValue()),
                UUID.fromString(node.get("accountId").stringValue()),
                node.get("accountVersion").longValue(),
                node.get("balance").longValue(),
                node.get("grossKopeks").longValue(),
                node.get("stampsEarned").intValue(),
                readIds(node.get("issuedRewardIds")),
                nullableLong(node, "openCycleOrdinal"),
                nullableLong(node, "openCycleProgress"),
                nullableInt(node, "openCycleThreshold"),
                node);
    }

    private static List<UUID> readIds(JsonNode node) {
        List<UUID> ids = new ArrayList<>();
        if (node == null || node.isNull()) {
            return List.of();
        }
        for (int index = 0; index < node.size(); index++) {
            ids.add(UUID.fromString(node.get(index).stringValue()));
        }
        return List.copyOf(ids);
    }

    private static Long nullableLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.longValue();
    }

    private static Integer nullableInt(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.intValue();
    }

    private sealed interface Reservation {
        record Replay(StampPurchaseResult result) implements Reservation {
        }

        record Reserved(UUID operationId) implements Reservation {
        }
    }

    private record Existing(UUID id, String status, byte[] requestHash, String snapshot) {
    }

    private record Account(UUID id, long balance, long version) {
    }

    private record Allocation(long sequence, List<UUID> rewardIds) {
    }

    private record OpenCycle(long ordinal, long progress, int threshold) {
    }
}
