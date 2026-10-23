package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

public final class JdbcOutboxRepository {

    private static final String FENCE = """
            id = :id
              and lease_owner = :leaseOwner
              and lease_token = :leaseToken
              and lease_until > clock_timestamp()
              and published_at is null
              and dead_at is null
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public JdbcOutboxRepository(JdbcClient jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    public List<ClaimedEvent> claimBatch(int limit, String workerId, Duration lease, int maxAttempts) {
        if (limit < 1 || limit > 50) {
            throw new IllegalArgumentException("batch size");
        }
        if (workerId == null || workerId.isBlank() || workerId.length() > 100) {
            throw new IllegalArgumentException("worker id");
        }
        if (lease == null || lease.isZero() || lease.isNegative() || lease.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("lease");
        }
        int leaseMs = (int) lease.toMillis();
        return transactions.execute(status -> jdbc.sql("""
                with picked as (
                    select id
                    from infrastructure.outbox_event
                    where published_at is null
                      and dead_at is null
                      and attempt_count < :maxAttempts
                      and next_attempt_at <= clock_timestamp()
                      and (lease_until is null or lease_until <= clock_timestamp())
                    order by next_attempt_at, created_at, id
                    limit :batchSize
                    for update skip locked
                )
                update infrastructure.outbox_event as e
                set lease_owner = :workerId,
                    lease_token = gen_random_uuid(),
                    lease_until = clock_timestamp() + (:leaseMs * interval '1 millisecond'),
                    attempt_count = e.attempt_count + 1
                from picked
                where e.id = picked.id
                returning e.id, e.organization_id, e.producer, e.aggregate_type, e.aggregate_id,
                          e.event_type, e.schema_version, e.payload, e.correlation_id, e.created_at,
                          e.lease_owner, e.lease_token, e.lease_until, e.attempt_count
                """)
                .param("maxAttempts", maxAttempts)
                .param("batchSize", limit)
                .param("workerId", workerId)
                .param("leaseMs", leaseMs)
                .query(this::mapClaim)
                .list());
    }

    public int acknowledge(UUID eventId, String workerId, UUID leaseToken) {
        Integer updated = transactions.execute(status -> jdbc.sql("""
                update infrastructure.outbox_event
                set published_at = clock_timestamp(),
                    lease_owner = null,
                    lease_token = null,
                    lease_until = null,
                    last_error_code = null
                where %s
                """.formatted(FENCE))
                .param("id", eventId)
                .param("leaseOwner", workerId)
                .param("leaseToken", leaseToken)
                .update());
        return updated == null ? 0 : updated;
    }

    public int scheduleRetry(UUID eventId, String workerId, UUID leaseToken, Duration delay) {
        if (delay == null || delay.isNegative() || delay.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("delay");
        }
        int delayMs = (int) delay.toMillis();
        Integer updated = transactions.execute(status -> jdbc.sql("""
                update infrastructure.outbox_event
                set lease_owner = null,
                    lease_token = null,
                    lease_until = null,
                    last_error_code = :errorCode,
                    next_attempt_at = clock_timestamp() + (:delayMs * interval '1 millisecond')
                where %s
                """.formatted(FENCE))
                .param("errorCode", OutboxErrorCodes.DELIVERY_RETRYABLE)
                .param("delayMs", delayMs)
                .param("id", eventId)
                .param("leaseOwner", workerId)
                .param("leaseToken", leaseToken)
                .update());
        return updated == null ? 0 : updated;
    }

    public int markDead(UUID eventId, String workerId, UUID leaseToken, String errorCode) {
        requireAllowed(errorCode);
        Integer updated = transactions.execute(status -> jdbc.sql("""
                update infrastructure.outbox_event
                set dead_at = clock_timestamp(),
                    lease_owner = null,
                    lease_token = null,
                    lease_until = null,
                    last_error_code = :errorCode
                where %s
                """.formatted(FENCE))
                .param("errorCode", errorCode)
                .param("id", eventId)
                .param("leaseOwner", workerId)
                .param("leaseToken", leaseToken)
                .update());
        return updated == null ? 0 : updated;
    }

    public int reapExhausted(int maxAttempts, int batchSize) {
        if (batchSize < 1 || batchSize > 50) {
            throw new IllegalArgumentException("batch size");
        }
        Integer updated = transactions.execute(status -> jdbc.sql("""
                with picked as (
                    select id
                    from infrastructure.outbox_event
                    where published_at is null
                      and dead_at is null
                      and attempt_count >= :maxAttempts
                      and (lease_until is null or lease_until <= clock_timestamp())
                    order by created_at, id
                    limit :batchSize
                    for update skip locked
                )
                update infrastructure.outbox_event as e
                set dead_at = clock_timestamp(),
                    lease_owner = null,
                    lease_token = null,
                    lease_until = null,
                    last_error_code = :errorCode
                from picked
                where e.id = picked.id
                  and e.published_at is null
                  and e.dead_at is null
                  and e.attempt_count >= :maxAttempts
                  and (e.lease_until is null or e.lease_until <= clock_timestamp())
                """)
                .param("errorCode", OutboxErrorCodes.LEASE_EXPIRED_MAX_ATTEMPTS)
                .param("maxAttempts", maxAttempts)
                .param("batchSize", batchSize)
                .update());
        return updated == null ? 0 : updated;
    }

    private static void requireAllowed(String errorCode) {
        if (!OutboxErrorCodes.ALLOWED.contains(errorCode) || OutboxErrorCodes.DELIVERY_RETRYABLE.equals(errorCode)) {
            throw new IllegalArgumentException("error code");
        }
    }

    private ClaimedEvent mapClaim(ResultSet rs, int row) throws SQLException {
        return new ClaimedEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("organization_id", UUID.class),
                rs.getString("producer"),
                rs.getString("aggregate_type"),
                rs.getObject("aggregate_id", UUID.class),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                json.readTree(rs.getString("payload")),
                rs.getObject("correlation_id", UUID.class),
                instant(rs, "created_at"),
                rs.getString("lease_owner"),
                rs.getObject("lease_token", UUID.class),
                instant(rs, "lease_until"),
                rs.getInt("attempt_count"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
