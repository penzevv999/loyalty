package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcOutboxInspection {

    public static final String BACKLOG_SQL = """
            select count(*) filter (where published_at is null and dead_at is null) as pending,
                   count(*) filter (where published_at is not null) as published,
                   count(*) filter (where dead_at is not null) as dead,
                   min(created_at) filter (where published_at is null and dead_at is null) as oldest_pending_created_at
            from infrastructure.outbox_event
            """;

    public static final String DEAD_SQL = """
            select id, producer, event_type, attempt_count, next_attempt_at, lease_until,
                   last_error_code, created_at
            from infrastructure.outbox_event
            where dead_at is not null
            order by dead_at desc
            limit 50
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    public JdbcOutboxInspection(JdbcClient jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    public OutboxBacklog backlog() {
        return transactions.execute(status -> jdbc.sql(BACKLOG_SQL)
                .query((rs, row) -> new OutboxBacklog(
                        rs.getInt("pending"),
                        rs.getInt("published"),
                        rs.getInt("dead"),
                        instant(rs, "oldest_pending_created_at")))
                .single());
    }

    public List<DeadEventView> deadEvents() {
        return transactions.execute(status -> jdbc.sql(DEAD_SQL)
                .query(this::mapDead)
                .list());
    }

    private DeadEventView mapDead(ResultSet rs, int row) throws SQLException {
        return new DeadEventView(
                rs.getObject("id", UUID.class),
                rs.getString("producer"),
                rs.getString("event_type"),
                rs.getInt("attempt_count"),
                instant(rs, "next_attempt_at"),
                instant(rs, "lease_until"),
                rs.getString("last_error_code"),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
