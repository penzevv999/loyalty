package dev.loyalty.platform.loyalty.points;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.PointsPurchaseResult;
import dev.loyalty.platform.loyalty.config.LoyaltyTransactions;
import dev.loyalty.platform.loyalty.eligibility.LoyaltyEligibilityReader;
import dev.loyalty.platform.loyalty.idempotency.CanonicalRequestHasher;
import dev.loyalty.platform.loyalty.idempotency.IdempotencyScopes;
import dev.loyalty.platform.loyalty.idempotency.LoyaltyCommandSyntax;
import dev.loyalty.platform.loyalty.program.ResolvedProgram;
import dev.loyalty.platform.loyalty.program.SameModeProgramResolver;
import dev.loyalty.platform.loyalty.rules.PointsRules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

public final class JdbcPointsPurchaseExecutor implements PointsPurchaseExecutor {

    private final TransactionTemplate transactions;
    private final JdbcClient jdbc;
    private final LoyaltyEligibilityReader eligibility;
    private final SameModeProgramResolver programs;
    private final OutboxWriter outbox;
    private final ObjectMapper json;
    private final TransientConflictRetry retry;

    public JdbcPointsPurchaseExecutor(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            LoyaltyEligibilityReader eligibility,
            SameModeProgramResolver programs,
            OutboxWriter outbox,
            ObjectMapper json) {
        this(transactions, jdbc, eligibility, programs, outbox, json, TransientConflictRetry.commandRetries());
    }

    JdbcPointsPurchaseExecutor(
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
    public PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command) {
        LoyaltyCommandSyntax.check(command);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Points purchase requires its own transaction and cannot join an ambient transaction");
        }
        return retry.execute(() -> transactions.execute(status -> purchase(command)));
    }

    private PointsPurchaseResult purchase(PointsPurchaseCommand command) {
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
        if (!"POINTS".equals(program.programType()) || !(program.rules() instanceof PointsRules rules)) {
            throw new LoyaltyFailure(LoyaltyErrorCode.COMMAND_MODE_UNSUPPORTED);
        }
        PointsCalculator.checkRedemption(
                command.pointsToRedeem(), command.grossKopeks(), rules.maxRedemptionPercent());
        Account account = lockAccount(command.organizationId(), command.membershipId());
        OffsetDateTime effectiveAt = clock();
        expireDue(command, account, effectiveAt);
        account = reload(command.organizationId(), command.membershipId());
        reconcile(command.organizationId(), account, effectiveAt);
        if (command.pointsToRedeem() > account.balance()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        }
        long cash = PointsCalculator.cashKopeks(command.grossKopeks(), command.pointsToRedeem());
        long earned = PointsCalculator.earnedPoints(cash, rules.cashbackPercent());
        long sequence = account.version();
        sequence = spend(command, account, operationId, effectiveAt, sequence);
        if (earned > 0) {
            sequence = earn(command, account, operationId, effectiveAt, rules, earned, sequence);
        }
        account = reload(command.organizationId(), command.membershipId());
        if (account.version() != sequence) {
            throw new IllegalStateException("account version diverged from ledger sequence");
        }
        return complete(command, program.id(), operationId, account, cash, earned);
    }

    private Reservation reserve(PointsPurchaseCommand command, byte[] hash) {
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
                .param("scope", IdempotencyScopes.PURCHASE_POINTS)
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
                .param("scope", IdempotencyScopes.PURCHASE_POINTS)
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
        jdbc.sql("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (:organizationId, :membershipId, 'POINTS')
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
                  and asset_type = 'POINTS'
                for update
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .query((rs, row) -> new Account(
                        rs.getObject("id", UUID.class),
                        rs.getLong("balance"),
                        rs.getLong("version")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("points account was not created"));
    }

    private void expireDue(PointsPurchaseCommand command, Account account, OffsetDateTime effectiveAt) {
        jdbc.sql("""
                update loyalty.points_lot
                set state = 'EXPIRED'
                where organization_id = :organizationId
                  and account_id = :accountId
                  and state = 'ACTIVE'
                  and remaining_quantity = 0
                  and expires_at <= :effectiveAt
                """)
                .param("organizationId", command.organizationId())
                .param("accountId", account.id())
                .param("effectiveAt", effectiveAt)
                .update();
        List<Lot> due = jdbc.sql("""
                select id, remaining_quantity, expires_at
                from loyalty.points_lot
                where organization_id = :organizationId
                  and account_id = :accountId
                  and state = 'ACTIVE'
                  and remaining_quantity > 0
                  and expires_at <= :effectiveAt
                order by expires_at, id
                for update
                """)
                .param("organizationId", command.organizationId())
                .param("accountId", account.id())
                .param("effectiveAt", effectiveAt)
                .query((rs, row) -> new Lot(
                        rs.getObject("id", UUID.class),
                        rs.getLong("remaining_quantity"),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .list();
        long sequence = account.version();
        long balance = account.balance();
        for (Lot lot : due) {
            sequence++;
            UUID expireId = UUID.randomUUID();
            insertExpireOperation(command, expireId, lot);
            insertLedger(
                    command.organizationId(), command.membershipId(), expireId, account.id(),
                    "POINTS_EXPIRE", lot.remaining(), -lot.remaining(), -lot.remaining(), lot.id(), sequence);
            balance -= lot.remaining();
            int expired = jdbc.sql("""
                    update loyalty.points_lot
                    set state = 'EXPIRED'
                    where organization_id = :organizationId
                      and account_id = :accountId
                      and id = :id
                      and remaining_quantity = 0
                    """)
                    .param("organizationId", command.organizationId())
                    .param("accountId", account.id())
                    .param("id", lot.id())
                    .update();
            if (expired != 1) {
                throw new IllegalStateException("expired lot was not emptied");
            }
            appendOutbox(expireId, command.organizationId(), command.membershipId(), "EXPIRE",
                    account.id(), sequence, balance, 0, 0, lot.remaining());
        }
    }

    private void insertExpireOperation(PointsPurchaseCommand command, UUID expireId, Lot lot) {
        byte[] hash = expireHash(command.organizationId(), command.membershipId(), lot.id(), lot.expiresAt());
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("operationId", expireId.toString());
        snapshot.put("kind", "EXPIRE");
        snapshot.put("lotId", lot.id().toString());
        snapshot.put("pointsExpired", lot.remaining());
        jdbc.sql("""
                insert into loyalty.operation (
                    id, organization_id, membership_id, kind, status,
                    idempotency_scope, idempotency_key, request_hash,
                    response_snapshot, committed_at
                ) values (
                    :id, :organizationId, :membershipId, 'EXPIRE', 'COMPLETED',
                    :scope, :idempotencyKey, :requestHash,
                    cast(:snapshot as jsonb), clock_timestamp()
                )
                """)
                .param("id", expireId)
                .param("organizationId", command.organizationId())
                .param("membershipId", command.membershipId())
                .param("scope", IdempotencyScopes.EXPIRE_LOT)
                .param("idempotencyKey", lot.id().toString())
                .param("requestHash", hash)
                .param("snapshot", json.writeValueAsString(snapshot))
                .update();
    }

    private void limitAttempt() {
        jdbc.sql("select set_config('lock_timeout', '2000ms', true)").query(String.class).single();
        jdbc.sql("select set_config('statement_timeout', '10000ms', true)").query(String.class).single();
    }

    private void reconcile(UUID organizationId, Account account, OffsetDateTime effectiveAt) {
        if (account.balance() < 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_DEBT_NOT_SUPPORTED);
        }
        long live = jdbc.sql("""
                select coalesce(sum(remaining_quantity), 0)::bigint
                from loyalty.points_lot
                where organization_id = :organizationId
                  and account_id = :accountId
                  and state = 'ACTIVE'
                  and remaining_quantity > 0
                  and expires_at > :effectiveAt
                """)
                .param("organizationId", organizationId)
                .param("accountId", account.id())
                .param("effectiveAt", effectiveAt)
                .query(Long.class)
                .single();
        if (live != account.balance()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ACCOUNT_RECONCILIATION_REQUIRED);
        }
    }

    private long spend(
            PointsPurchaseCommand command, Account account, UUID operationId,
            OffsetDateTime effectiveAt, long sequence) {
        long left = command.pointsToRedeem();
        if (left == 0) {
            return sequence;
        }
        List<Lot> lots = jdbc.sql("""
                select id, remaining_quantity, expires_at
                from loyalty.points_lot
                where organization_id = :organizationId
                  and account_id = :accountId
                  and state = 'ACTIVE'
                  and remaining_quantity > 0
                  and expires_at > :effectiveAt
                order by expires_at, id
                for update
                """)
                .param("organizationId", command.organizationId())
                .param("accountId", account.id())
                .param("effectiveAt", effectiveAt)
                .query((rs, row) -> new Lot(
                        rs.getObject("id", UUID.class),
                        rs.getLong("remaining_quantity"),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .list();
        for (Lot lot : lots) {
            if (left == 0) {
                break;
            }
            long debit = Math.min(lot.remaining(), left);
            sequence++;
            insertLedger(
                    command.organizationId(), command.membershipId(), operationId, account.id(),
                    "POINTS_SPEND", debit, -debit, -debit, lot.id(), sequence);
            left -= debit;
        }
        if (left != 0) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        }
        return sequence;
    }

    private long earn(
            PointsPurchaseCommand command, Account account, UUID operationId,
            OffsetDateTime effectiveAt, PointsRules rules, long earned, long sequence) {
        UUID lotId = UUID.randomUUID();
        OffsetDateTime expiresAt = effectiveAt.plusSeconds(Math.multiplyExact(rules.pointsLifetimeDays(), 86_400L));
        jdbc.sql("""
                insert into loyalty.points_lot (
                    id, organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state
                ) values (
                    :id, :organizationId, :accountId, :membershipId, :originOperationId,
                    :originalQuantity, 0, :expiresAt, 'ACTIVE'
                )
                """)
                .param("id", lotId)
                .param("organizationId", command.organizationId())
                .param("accountId", account.id())
                .param("membershipId", command.membershipId())
                .param("originOperationId", operationId)
                .param("originalQuantity", earned)
                .param("expiresAt", expiresAt)
                .update();
        sequence++;
        insertLedger(
                command.organizationId(), command.membershipId(), operationId, account.id(),
                "POINTS_EARN", earned, earned, earned, lotId, sequence);
        return sequence;
    }

    private PointsPurchaseResult complete(
            PointsPurchaseCommand command, UUID programVersionId, UUID operationId,
            Account account, long cash, long earned) {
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
        snapshot.put("cashKopeks", cash);
        snapshot.put("pointsRedeemed", command.pointsToRedeem());
        snapshot.put("pointsEarned", earned);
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
                .param("cashKopeks", cash)
                .param("id", operationId)
                .param("organizationId", command.organizationId())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("purchase operation was not pending");
        }
        appendOutbox(
                operationId, command.organizationId(), command.membershipId(), "PURCHASE",
                account.id(), account.version(), account.balance(), command.pointsToRedeem(), earned, 0);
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
            UUID operationId, UUID organizationId, UUID membershipId, String kind,
            UUID accountId, long version, long balance, long redeemed, long earned, long expired) {
        ObjectNode payload = json.createObjectNode();
        payload.put("organizationId", organizationId.toString());
        payload.put("membershipId", membershipId.toString());
        payload.put("operationId", operationId.toString());
        payload.put("kind", kind);
        payload.put("accountId", accountId.toString());
        payload.put("assetType", "POINTS");
        payload.put("accountVersion", version);
        payload.put("balance", balance);
        payload.put("pointsRedeemed", redeemed);
        payload.put("pointsEarned", earned);
        payload.put("pointsExpired", expired);
        payload.putArray("rewardIds");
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

    private void insertLedger(
            UUID organizationId, UUID membershipId, UUID operationId, UUID accountId,
            String entryType, long nominal, long accountDelta, Long lotDelta, UUID lotId, long sequence) {
        jdbc.sql("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, lot_delta, points_lot_id, account_sequence
                ) values (
                    :organizationId, :membershipId, :operationId, :accountId, :entryType,
                    :nominal, :accountDelta, :lotDelta, :lotId, :sequence
                )
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .param("operationId", operationId)
                .param("accountId", accountId)
                .param("entryType", entryType)
                .param("nominal", nominal)
                .param("accountDelta", accountDelta)
                .param("lotDelta", lotDelta)
                .param("lotId", lotId)
                .param("sequence", sequence)
                .update();
    }

    private Account reload(UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select id, balance, version
                from loyalty.account
                where organization_id = :organizationId
                  and membership_id = :membershipId
                  and asset_type = 'POINTS'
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

    private PointsPurchaseResult fromSnapshot(String stored) {
        JsonNode node = json.readTree(stored);
        return new PointsPurchaseResult(
                UUID.fromString(node.get("operationId").stringValue()),
                UUID.fromString(node.get("organizationId").stringValue()),
                UUID.fromString(node.get("membershipId").stringValue()),
                UUID.fromString(node.get("programVersionId").stringValue()),
                Instant.parse(node.get("committedAt").stringValue()),
                UUID.fromString(node.get("accountId").stringValue()),
                node.get("accountVersion").longValue(),
                node.get("balance").longValue(),
                node.get("grossKopeks").longValue(),
                node.get("cashKopeks").longValue(),
                node.get("pointsRedeemed").longValue(),
                node.get("pointsEarned").longValue(),
                node);
    }

    private static byte[] expireHash(UUID organizationId, UUID membershipId, UUID lotId, OffsetDateTime expiresAt) {
        String canonical = String.join("\n",
                "loyalty.command.v1",
                "scope=" + IdempotencyScopes.EXPIRE_LOT,
                "organizationId=" + organizationId,
                "membershipId=" + membershipId,
                "lotId=" + lotId,
                "expiresAt=" + expiresAt.toInstant());
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private sealed interface Reservation {
        record Replay(PointsPurchaseResult result) implements Reservation {
        }

        record Reserved(UUID operationId) implements Reservation {
        }
    }

    private record Existing(UUID id, String status, byte[] requestHash, String snapshot) {
    }

    private record Account(UUID id, long balance, long version) {
    }

    private record Lot(UUID id, long remaining, OffsetDateTime expiresAt) {
    }
}
