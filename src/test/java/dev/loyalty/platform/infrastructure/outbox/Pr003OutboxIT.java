package dev.loyalty.platform.infrastructure.outbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxDraftRejectedException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventConflictException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxMessage;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransactionRequiredException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransport;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.infrastructure.outbox.api.PermanentDeliveryException;
import dev.loyalty.platform.infrastructure.outbox.api.RetryableDeliveryException;
import dev.loyalty.platform.infrastructure.outbox.jdbc.ClaimedEvent;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxInspection;
import dev.loyalty.platform.infrastructure.outbox.jdbc.JdbcOutboxRepository;
import dev.loyalty.platform.infrastructure.outbox.jdbc.OutboxErrorCodes;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxDispatchService;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxDispatchSettings;
import dev.loyalty.platform.infrastructure.outbox.worker.OutboxPoller;
import dev.loyalty.platform.infrastructure.outbox.worker.PollResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr003OutboxIT {

    private static final String V1_SHA1 = "abcb135eb6053cceeaf5c48e03e473162d6c0b4e";
    private static final String V2_SHA1 = "82646a2af67e17ff32b69f8b0f6dcf35061506fb";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    Flyway flyway;

    @Autowired
    OutboxWriter writer;

    @Autowired
    JdbcOutboxRepository repository;

    @Autowired
    JdbcOutboxInspection inspection;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    ObjectMapper json;

    @Autowired
    ApplicationContext context;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @BeforeEach
    void fixtures() {
        jdbc.execute("create schema if not exists outbox_test");
        jdbc.execute("""
                create table if not exists outbox_test.test_fixture_action (
                    id uuid primary key,
                    marker text not null
                )
                """);
        jdbc.execute("""
                create table if not exists outbox_test.processed_event (
                    id uuid primary key
                )
                """);
        jdbc.execute("""
                create table if not exists outbox_test.business_effect (
                    event_id uuid primary key,
                    applied integer not null
                )
                """);
        jdbc.execute("""
                truncate outbox_test.test_fixture_action,
                         outbox_test.processed_event,
                         outbox_test.business_effect,
                         infrastructure.outbox_event
                """);
    }

    @Test
    void obx01To03MigrationSchemaAndEnvelopeGuard() throws Exception {
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForList("select version from flyway_schema_history order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        assertThat(jdbc.queryForObject("select bool_and(success) from flyway_schema_history", Boolean.class)).isTrue();
        flyway.migrate();
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class)).isEqualTo(10);

        assertThat(sha1(Path.of("src/main/resources/db/migration/V1__bootstrap.sql"))).isEqualTo(V1_SHA1);
        assertThat(sha1(Path.of("src/main/resources/db/migration/V2__identity_organizations_customers.sql"))).isEqualTo(V2_SHA1);
        assertThat(Files.readAllBytes(Path.of("src/main/resources/db/migration/V3__infrastructure_outbox.sql")))
                .isEqualTo(Files.readAllBytes(Path.of("spec/db/migration-candidate/V3__infrastructure_outbox.sql")));
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.schemata
                where schema_name in ('billing', 'wallet')
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.tables
                where table_schema = 'loyalty' and table_type = 'BASE TABLE'
                """, Integer.class)).isEqualTo(9);

        assertThat(jdbc.queryForList("""
                select indexname from pg_indexes
                where schemaname = 'infrastructure' and tablename = 'outbox_event'
                order by 1
                """, String.class)).containsExactly(
                "idx_outbox_lease_until", "idx_outbox_org_created", "idx_outbox_ready", "outbox_event_pkey");
        assertThat(jdbc.queryForObject("""
                select count(*) from pg_trigger
                where tgrelid = 'infrastructure.outbox_event'::regclass and not tgisinternal
                  and tgname = 'trg_outbox_guard_envelope'
                """, Integer.class)).isEqualTo(1);

        UUID id = append("{\"amount\":1}");
        assertThatThrownBy(() -> jdbc.update(
                "update infrastructure.outbox_event set payload = '{\"amount\":2}'::jsonb where id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("delete from infrastructure.outbox_event where id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("update infrastructure.outbox_event set attempt_count = attempt_count where id = ?", id);
        assertThat(jdbc.queryForObject(
                "select payload = '{\"amount\":1}'::jsonb from infrastructure.outbox_event where id = ?",
                Boolean.class, id)).isTrue();
        assertThatThrownBy(() -> jdbc.update(
                "insert into infrastructure.outbox_event (id, producer, aggregate_type, aggregate_id, event_type, payload) "
                        + "values (?, 'pr003.test', 'loyalty.operation', ?, 'loyalty.operation.completed', '[]'::jsonb)",
                UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void obx04PreservesNullableAndExplicitOrganizationScope() {
        UUID platform = UUID.randomUUID();
        UUID tenantEvent = UUID.randomUUID();
        UUID org = UUID.randomUUID();
        commit(() -> {
            writer.append(event(platform, null, platform, "{\"scope\":\"platform\"}", null));
            writer.append(event(tenantEvent, org, tenantEvent, "{\"scope\":\"tenant\"}", null));
        });
        assertThat(jdbc.queryForObject(
                "select organization_id is null from infrastructure.outbox_event where id = ?",
                Boolean.class, platform)).isTrue();
        assertThat(jdbc.queryForObject(
                "select organization_id from infrastructure.outbox_event where id = ?",
                UUID.class, tenantEvent)).isEqualTo(org);
    }

    @Test
    void obx05And06BusinessRowAndEventCommitOrRollBackTogether() {
        UUID kept = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        commit(() -> {
            jdbc.update("insert into outbox_test.test_fixture_action (id, marker) values (?, ?)", kept, "kept");
            writer.append(event(eventId, null, kept, "{\"amount\":1}", null));
        });
        assertThat(count("outbox_test.test_fixture_action", kept)).isEqualTo(1);
        assertThat(count("infrastructure.outbox_event", eventId)).isEqualTo(1);

        UUID dropped = UUID.randomUUID();
        UUID droppedEvent = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            jdbc.update("insert into outbox_test.test_fixture_action (id, marker) values (?, ?)", dropped, "dropped");
            writer.append(event(droppedEvent, null, dropped, "{\"amount\":1}", null));
            status.setRollbackOnly();
        });
        assertThat(count("outbox_test.test_fixture_action", dropped)).isZero();
        assertThat(count("infrastructure.outbox_event", droppedEvent)).isZero();
    }

    @Test
    void obx07ConflictRollsBackTheBusinessRow() {
        UUID eventId = UUID.randomUUID();
        UUID aggregate = UUID.randomUUID();
        commit(() -> writer.append(event(eventId, null, aggregate, "{\"amount\":1}", null)));
        UUID business = UUID.randomUUID();
        assertThatThrownBy(() -> commit(() -> {
            jdbc.update("insert into outbox_test.test_fixture_action (id, marker) values (?, ?)", business, "lost");
            writer.append(event(eventId, null, aggregate, "{\"amount\":2}", null));
        })).isInstanceOf(OutboxEventConflictException.class);
        assertThat(count("outbox_test.test_fixture_action", business)).isZero();
        assertThat(jdbc.queryForObject(
                "select payload = '{\"amount\":1}'::jsonb from infrastructure.outbox_event where id = ?",
                Boolean.class, eventId)).isTrue();
    }

    @Test
    void obx08RejectsCallOutsideAWriteTransaction() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> writer.append(event(id, null, id, "{\"amount\":1}", null)))
                .isInstanceOf(OutboxTransactionRequiredException.class);
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.executeWithoutResult(status ->
                writer.append(event(id, null, id, "{\"amount\":1}", null))))
                .isInstanceOf(OutboxTransactionRequiredException.class);
        assertThat(count("infrastructure.outbox_event", id)).isZero();
    }

    @Test
    void obx09IdenticalReplayIsANoOpAndDifferentContentsConflict() {
        UUID id = UUID.randomUUID();
        UUID aggregate = UUID.randomUUID();
        UUID correlation = UUID.randomUUID();
        commit(() -> writer.append(event(id, null, aggregate, "{\"b\":1,\"a\":2}", correlation)));
        var created = jdbc.queryForObject(
                "select created_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, id);
        jdbc.update("""
                update infrastructure.outbox_event
                set published_at = clock_timestamp()
                where id = ? and lease_owner is null
                """, id);
        commit(() -> assertThat(writer.append(event(id, null, aggregate, "{\"a\":2,\"b\":1}", correlation))).isEqualTo(id));
        assertThat(jdbc.queryForObject(
                "select created_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, id)).isEqualTo(created);
        assertThat(jdbc.queryForObject(
                "select attempt_count = 0 and published_at is not null and payload = '{\"a\":2,\"b\":1}'::jsonb "
                        + "from infrastructure.outbox_event where id = ?",
                Boolean.class, id)).isTrue();
        assertThatThrownBy(() -> commit(() -> writer.append(event(id, null, aggregate, "{\"a\":3}", correlation))))
                .isInstanceOf(OutboxEventConflictException.class);
    }

    @Test
    @Timeout(20)
    void obx10ParallelWritersDoNotHideAPayloadConflict() throws Exception {
        UUID id = UUID.randomUUID();
        UUID aggregate = UUID.randomUUID();
        UUID firstBusiness = UUID.randomUUID();
        UUID secondBusiness = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> first = pool.submit(() -> writeCompeting(ready, start, firstBusiness, id, aggregate, "{\"amount\":1}"));
            Future<Boolean> second = pool.submit(() -> writeCompeting(ready, start, secondBusiness, id, aggregate, "{\"amount\":2}"));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int successes = (first.get(10, TimeUnit.SECONDS) ? 1 : 0) + (second.get(10, TimeUnit.SECONDS) ? 1 : 0);
            assertThat(successes).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("infrastructure.outbox_event", id)).isEqualTo(1);
        Integer businessRows = jdbc.queryForObject(
                "select count(*) from outbox_test.test_fixture_action where id in (?, ?)",
                Integer.class, firstBusiness, secondBusiness);
        assertThat(businessRows).isEqualTo(1);
        Boolean onePayload = jdbc.queryForObject("""
                select payload = '{"amount":1}'::jsonb or payload = '{"amount":2}'::jsonb
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, id);
        assertThat(onePayload).isTrue();
    }

    @Test
    void obx11RejectsInvalidDraftsAndBindsPayload() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> commit(() -> writer.append(event(null, null, id, "{\"amount\":1}", null))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThatThrownBy(() -> commit(() -> writer.append(
                new OutboxEventDraft(id, null, "pr003.test", "loyalty.operation", id,
                        "loyalty.operation.completed", 1, json.readTree("[1]"), null))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThatThrownBy(() -> commit(() -> writer.append(
                new OutboxEventDraft(id, null, "Bad", "loyalty.operation", id,
                        "loyalty.operation.completed", 1, json.readTree("{\"amount\":1}"), null))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThatThrownBy(() -> commit(() -> writer.append(
                new OutboxEventDraft(id, null, "pr003.test", "loyalty.operation", id,
                        "loyalty.operation.completed", 0, json.readTree("{\"amount\":1}"), null))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        String large = "a".repeat(70_000);
        assertThatThrownBy(() -> commit(() -> writer.append(event(id, null, id, "{\"k\":\"" + large + "\"}", null))))
                .isInstanceOf(OutboxDraftRejectedException.class);
        assertThat(count("infrastructure.outbox_event", id)).isZero();

        UUID stored = UUID.randomUUID();
        commit(() -> writer.append(event(stored, null, stored, "{\"q\":\"'; drop table infrastructure.outbox_event; --\"}", null)));
        assertThat(jdbc.queryForObject(
                "select payload->>'q' from infrastructure.outbox_event where id = ?",
                String.class, stored)).contains("drop table");
        assertThat(jdbc.queryForObject(
                "select to_regclass('infrastructure.outbox_event') is not null", Boolean.class)).isTrue();
    }

    @Test
    @Timeout(20)
    void obx12And20ConcurrentClaimsAreExclusiveAndDoNotWait() throws Exception {
        UUID first = append("{\"n\":1}");
        UUID second = append("{\"n\":2}");
        List<UUID> claimed = claimConcurrently(first, second);
        assertThat(claimed).containsExactlyInAnyOrder(first, second);

        UUID only = append("{\"n\":3}");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<List<UUID>> left = pool.submit(() -> claimOne(ready, start, "worker-left"));
            Future<List<UUID>> right = pool.submit(() -> claimOne(ready, start, "worker-right"));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<UUID> winners = new ArrayList<>();
            winners.addAll(left.get(10, TimeUnit.SECONDS));
            winners.addAll(right.get(10, TimeUnit.SECONDS));
            assertThat(winners).containsExactly(only);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from infrastructure.outbox_event
                where id = ? and lease_token is not null and lease_until > clock_timestamp()
                """, Integer.class, only)).isEqualTo(1);

        UUID locked = append("{\"n\":4}");
        UUID free = append("{\"n\":5}");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement pid = connection.prepareStatement("select pg_backend_pid()");
                 ResultSet ids = pid.executeQuery()) {
                assertThat(ids.next()).isTrue();
                int holder = ids.getInt(1);
                try (PreparedStatement lock = connection.prepareStatement(
                        "select id from infrastructure.outbox_event where id = ? for update")) {
                    lock.setObject(1, locked);
                    try (ResultSet lockedRow = lock.executeQuery()) {
                        assertThat(lockedRow.next()).isTrue();
                    }
                    long started = System.nanoTime();
                    List<ClaimedEvent> batch = repository.claimBatch(10, "worker-skip", Duration.ofSeconds(30), 12);
                    long elapsedMs = (System.nanoTime() - started) / 1_000_000;
                    assertThat(elapsedMs).isLessThan(2_000);
                    assertThat(batch).extracting(ClaimedEvent::id).containsExactly(free);
                    Integer held = jdbc.queryForObject("""
                            select count(*) from pg_locks
                            where pid = ? and granted
                              and relation = 'infrastructure.outbox_event'::regclass
                            """, Integer.class, holder);
                    String state = jdbc.queryForObject(
                            "select state from pg_stat_activity where pid = ?", String.class, holder);
                    assertThat(held).isGreaterThan(0);
                    assertThat(state).isIn("active", "idle in transaction");
                    assertThat(jdbc.queryForObject(
                            "select attempt_count from infrastructure.outbox_event where id = ?",
                            Integer.class, locked)).isZero();
                }
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void obx13And14ClaimPreservesEnvelopeAndSkipsNotDueOrFinishedRows() {
        UUID id = append("{\"amount\":7}");
        var created = jdbc.queryForObject(
                "select created_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, id);
        ClaimedEvent claimed = repository.claimBatch(1, "worker-a", Duration.ofSeconds(30), 12).get(0);
        assertThat(claimed.id()).isEqualTo(id);
        assertThat(claimed.attemptCount()).isEqualTo(1);
        assertThat(claimed.leaseOwner()).isEqualTo("worker-a");
        assertThat(claimed.leaseToken()).isNotNull();
        assertThat(claimed.leaseUntil()).isAfter(java.time.Instant.now().minusSeconds(1));
        assertThat(claimed.payload().get("amount").asInt()).isEqualTo(7);
        assertThat(claimed.createdAt()).isEqualTo(created.toInstant());
        assertThat(repository.claimBatch(5, "worker-b", Duration.ofSeconds(30), 12)).isEmpty();

        UUID future = append("{\"amount\":1}");
        jdbc.update("""
                update infrastructure.outbox_event
                set next_attempt_at = clock_timestamp() + interval '1 day'
                where id = ?
                """, future);
        UUID published = append("{\"amount\":1}");
        jdbc.update("update infrastructure.outbox_event set published_at = clock_timestamp() where id = ?", published);
        UUID dead = append("{\"amount\":1}");
        jdbc.update("update infrastructure.outbox_event set dead_at = clock_timestamp() where id = ?", dead);
        assertThat(repository.claimBatch(10, "worker-c", Duration.ofSeconds(30), 12)).isEmpty();
    }

    @Test
    void obx15DeliverRunsAfterClaimCommitAndOutsideATransaction() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean inTransaction = new AtomicBoolean(true);
        AtomicBoolean sawLease = new AtomicBoolean(false);
        OutboxTransport transport = message -> {
            calls.incrementAndGet();
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            sawLease.set(Boolean.TRUE.equals(jdbc.queryForObject("""
                    select lease_token is not null and attempt_count = 1
                    from infrastructure.outbox_event where id = ?
                    """, Boolean.class, message.eventId())));
        };
        UUID id = UUID.randomUUID();
        commit(() -> {
            writer.append(event(id, null, id, "{\"amount\":1}", null));
            assertThat(calls).hasValue(0);
        });
        assertThat(calls).hasValue(0);
        PollResult result = poller(transport, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofMinutes(15), 12).pollOnce();
        assertThat(result.published()).isEqualTo(1);
        assertThat(calls).hasValue(1);
        assertThat(inTransaction).isFalse();
        assertThat(sawLease).isTrue();
    }

    @Test
    void obx16And25AckIsFencedAndASecondOrStaleUpdateDoesNotMutate() {
        UUID id = append("{\"amount\":4}");
        ClaimedEvent claimed = repository.claimBatch(1, "worker-a", Duration.ofSeconds(30), 12).get(0);
        assertThat(repository.acknowledge(id, claimed.leaseOwner(), claimed.leaseToken())).isEqualTo(1);
        var publishedAt = jdbc.queryForObject(
                "select published_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, id);
        assertThat(repository.acknowledge(id, claimed.leaseOwner(), claimed.leaseToken())).isZero();
        assertThat(repository.scheduleRetry(id, claimed.leaseOwner(), claimed.leaseToken(), Duration.ofSeconds(5))).isZero();
        assertThat(repository.markDead(id, claimed.leaseOwner(), claimed.leaseToken(), OutboxErrorCodes.DELIVERY_PERMANENT)).isZero();
        assertThat(jdbc.queryForObject("""
                select published_at = ? and dead_at is null and lease_token is null
                   and payload = '{"amount":4}'::jsonb
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, publishedAt, id)).isTrue();
    }

    @Test
    void obx17StaleWorkerCannotAckOrNackAfterReclaim() {
        UUID id = append("{\"amount\":1}");
        ClaimedEvent first = repository.claimBatch(1, "worker-a", Duration.ofMillis(300), 12).get(0);
        await().atMost(Duration.ofSeconds(5)).until(() -> leaseExpired(id));
        ClaimedEvent second = repository.claimBatch(1, "worker-b", Duration.ofSeconds(30), 12).get(0);
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(second.attemptCount()).isEqualTo(2);
        assertThat(repository.acknowledge(id, first.leaseOwner(), first.leaseToken())).isZero();
        assertThat(repository.scheduleRetry(id, first.leaseOwner(), first.leaseToken(), Duration.ofSeconds(5))).isZero();
        assertThat(repository.acknowledge(id, second.leaseOwner(), second.leaseToken())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select published_at is not null and dead_at is null from infrastructure.outbox_event where id = ?",
                Boolean.class, id)).isTrue();
    }

    @Test
    void obx18ExpiredClaimIsReclaimedWithANewToken() {
        UUID id = append("{\"amount\":1}");
        ClaimedEvent first = repository.claimBatch(1, "worker-a", Duration.ofMillis(300), 12).get(0);
        await().atMost(Duration.ofSeconds(5)).until(() -> leaseExpired(id));
        ClaimedEvent second = repository.claimBatch(1, "worker-b", Duration.ofSeconds(30), 12).get(0);
        assertThat(second.id()).isEqualTo(id);
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(second.attemptCount()).isEqualTo(first.attemptCount() + 1);
        assertThat(second.payload().get("amount").asInt()).isEqualTo(1);
    }

    @Test
    void obx19RedeliveryAfterConsumerCommitDoesNotDuplicateTheBusinessEffect() {
        UUID id = append("{\"amount\":1}");
        DedupConsumer consumer = new DedupConsumer();
        ClaimedEvent first = repository.claimBatch(1, "worker-a", Duration.ofMillis(300), 12).get(0);
        consumer.deliver(first.message());
        await().atMost(Duration.ofSeconds(5)).until(() -> leaseExpired(id));
        ClaimedEvent second = repository.claimBatch(1, "worker-b", Duration.ofSeconds(30), 12).get(0);
        consumer.deliver(second.message());
        assertThat(second.id()).isEqualTo(id);
        assertThat(jdbc.queryForObject("select count(*) from outbox_test.processed_event", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from outbox_test.business_effect", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select applied from outbox_test.business_effect where event_id = ?", Integer.class, id))
                .isEqualTo(1);
        assertThat(repository.acknowledge(id, second.leaseOwner(), second.leaseToken())).isEqualTo(1);
    }

    @Test
    void obx21StoresSanitizedBackoffAndDoesNotLogPayload() {
        UUID id = append("{\"marker\":\"do-not-log-payload-marker\"}");
        ListAppender<ILoggingEvent> logs = attachLogs();
        try {
            OutboxTransport transport = message -> {
                throw new RuntimeException("phone +79991234567 session secret-token-value");
            };
            PollResult result = poller(transport, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofMinutes(15), 12)
                    .pollOnce();
            assertThat(result.retryScheduled()).isEqualTo(1);
            Double seconds = jdbc.queryForObject("""
                    select extract(epoch from (next_attempt_at - clock_timestamp()))
                    from infrastructure.outbox_event where id = ?
                    """, Double.class, id);
            assertThat(seconds).isBetween(3.0, 5.5);
            assertThat(jdbc.queryForObject("""
                    select last_error_code = 'DELIVERY_RETRYABLE'
                       and lease_token is null
                       and payload->>'marker' = 'do-not-log-payload-marker'
                    from infrastructure.outbox_event where id = ?
                    """, Boolean.class, id)).isTrue();
            assertThat(logs.list).isNotEmpty();
            assertThat(logs.list).allSatisfy(event -> {
                String text = event.getFormattedMessage();
                assertThat(text).doesNotContain("do-not-log-payload-marker")
                        .doesNotContain("+79991234567")
                        .doesNotContain("secret-token-value");
            });
        } finally {
            detachLogs(logs);
        }

        UUID ten = append("{\"amount\":10}");
        ClaimedEvent claimed = repository.claimBatch(1, "worker-delay", Duration.ofSeconds(30), 12).get(0);
        assertThat(repository.scheduleRetry(ten, claimed.leaseOwner(), claimed.leaseToken(), Duration.ofSeconds(10))).isEqualTo(1);
        Double stored = jdbc.queryForObject("""
                select extract(epoch from (next_attempt_at - clock_timestamp()))
                from infrastructure.outbox_event where id = ?
                """, Double.class, ten);
        assertThat(stored).isBetween(8.0, 10.5);
        assertThat(OutboxErrorCodes.ALLOWED).contains("DELIVERY_RETRYABLE", "DELIVERY_PERMANENT", "RETRY_EXHAUSTED",
                "LEASE_EXPIRED_MAX_ATTEMPTS");
    }

    @Test
    void obx22PermanentFailureIsDeadOnTheFirstAttempt() {
        UUID id = append("{\"amount\":1}");
        PollResult result = poller(message -> {
            throw new PermanentDeliveryException();
        }, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(20), 12).pollOnce();
        assertThat(result.dead()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select dead_at is not null and published_at is null and attempt_count = 1
                   and last_error_code = 'DELIVERY_PERMANENT' and lease_token is null
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, id)).isTrue();
        assertThat(poller(message -> {
        }, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(20), 12).pollOnce().claimed()).isZero();
    }

    @Test
    void obx23TwelfthRetryableAttemptBecomesDeadWithoutDeletingTheRow() {
        UUID id = append("{\"amount\":1}");
        OutboxPoller poller = poller(message -> {
            throw new RetryableDeliveryException();
        }, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(20), 12);
        for (int attempt = 1; attempt <= 12; attempt++) {
            if (attempt > 1) {
                await().atMost(Duration.ofSeconds(2)).until(() -> due(id));
            }
            PollResult result = poller.pollOnce();
            if (attempt < 12) {
                assertThat(result.retryScheduled()).isEqualTo(1);
            } else {
                assertThat(result.dead()).isEqualTo(1);
            }
        }
        assertThat(jdbc.queryForObject("""
                select attempt_count = 12 and dead_at is not null and published_at is null
                   and last_error_code = 'RETRY_EXHAUSTED'
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, id)).isTrue();
        assertThat(count("infrastructure.outbox_event", id)).isEqualTo(1);
        assertThat(poller.pollOnce().claimed()).isZero();
    }

    @Test
    void obx24ReaperMarksAnExpiredTwelfthClaimAndAnUnleasedExhaustedRowDead() {
        UUID crashed = append("{\"amount\":1}");
        jdbc.update("update infrastructure.outbox_event set attempt_count = 11 where id = ?", crashed);
        ClaimedEvent claimed = repository.claimBatch(1, "worker-crash", Duration.ofMillis(300), 12).get(0);
        assertThat(claimed.attemptCount()).isEqualTo(12);
        await().atMost(Duration.ofSeconds(5)).until(() -> leaseExpired(crashed));
        PollResult reaped = poller(message -> {
            throw new IllegalStateException("must not deliver a reaped row");
        }, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(20), 12).pollOnce();
        assertThat(reaped.claimed()).isZero();
        assertThat(reaped.dead()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select dead_at is not null and published_at is null and lease_token is null
                   and last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS'
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, crashed)).isTrue();

        UUID stranded = append("{\"amount\":2}");
        jdbc.update("update infrastructure.outbox_event set attempt_count = 12 where id = ?", stranded);
        PollResult strandedResult = poller(message -> {
        }, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(20), 12).pollOnce();
        assertThat(strandedResult.dead()).isEqualTo(1);
        assertThat(strandedResult.claimed()).isZero();
        assertThat(jdbc.queryForObject(
                "select dead_at is not null from infrastructure.outbox_event where id = ?",
                Boolean.class, stranded)).isTrue();
    }

    @Test
    @Timeout(20)
    void reaperSkipsALockedExhaustedRowAndStillDeliversAnIndependentEvent() throws Exception {
        UUID locked = append("{\"role\":\"locked\"}");
        UUID liveLease = append("{\"role\":\"live\"}");
        UUID otherExhausted = append("{\"role\":\"other\"}");
        UUID ready = append("{\"role\":\"ready\"}");
        jdbc.update("update infrastructure.outbox_event set attempt_count = 12 where id in (?, ?)", locked, otherExhausted);
        jdbc.update("""
                update infrastructure.outbox_event
                set attempt_count = 12,
                    lease_owner = 'live-holder',
                    lease_token = gen_random_uuid(),
                    lease_until = clock_timestamp() + interval '30 minutes'
                where id = ?
                """, liveLease);
        List<UUID> delivered = new CopyOnWriteArrayList<>();
        OutboxPoller dispatcher = boundedPoller(message -> delivered.add(message.eventId()), 1, "worker-d1");
        java.time.OffsetDateTime otherDeadAtBeforeRelease = null;
        ExecutorService pollThread = Executors.newSingleThreadExecutor();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement pid = connection.prepareStatement("select pg_backend_pid()");
                 ResultSet backend = pid.executeQuery()) {
                assertThat(backend.next()).isTrue();
                int holder = backend.getInt(1);
                try (PreparedStatement lock = connection.prepareStatement(
                        "select id from infrastructure.outbox_event where id = ? for update")) {
                    lock.setObject(1, locked);
                    try (ResultSet lockedRow = lock.executeQuery()) {
                        assertThat(lockedRow.next()).isTrue();
                    }
                    long started = System.nanoTime();
                    PollResult first = pollThread.submit(dispatcher::pollOnce).get(2, TimeUnit.SECONDS);
                    long elapsedMs = (System.nanoTime() - started) / 1_000_000;
                    assertThat(elapsedMs).isLessThan(2_000);
                    assertThat(first.claimed()).isEqualTo(1);
                    assertThat(first.published()).isEqualTo(1);
                    assertThat(first.dead()).isEqualTo(1);
                    assertThat(delivered).containsExactly(ready);
                    assertThat(deadState(locked)).isFalse();
                    assertThat(deadState(otherExhausted)).isTrue();
                    assertThat(deadState(liveLease)).isFalse();
                    assertThat(jdbc.queryForObject("""
                            select lease_owner = 'live-holder' and lease_until > clock_timestamp()
                               and attempt_count = 12 and published_at is null
                            from infrastructure.outbox_event where id = ?
                            """, Boolean.class, liveLease)).isTrue();
                    Integer held = jdbc.queryForObject("""
                            select count(*) from pg_locks
                            where pid = ? and granted
                              and relation = 'infrastructure.outbox_event'::regclass
                            """, Integer.class, holder);
                    assertThat(held).isGreaterThan(0);
                    assertThat(jdbc.queryForObject(
                            "select attempt_count from infrastructure.outbox_event where id = ?",
                            Integer.class, ready)).isEqualTo(1);
                    otherDeadAtBeforeRelease = jdbc.queryForObject(
                            "select dead_at from infrastructure.outbox_event where id = ?",
                            java.time.OffsetDateTime.class, otherExhausted);
                }
            } finally {
                connection.rollback();
            }
        } finally {
            pollThread.shutdownNow();
        }
        assertThat(otherDeadAtBeforeRelease).isNotNull();

        PollResult second = dispatcher.pollOnce();
        assertThat(second.dead()).isEqualTo(1);
        assertThat(second.claimed()).isZero();
        assertThat(delivered).containsExactly(ready);
        assertThat(deadState(locked)).isTrue();
        assertThat(jdbc.queryForObject("""
                select attempt_count = 12 and published_at is null and lease_token is null
                   and last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS'
                   and payload = '{"role":"locked"}'::jsonb
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, locked)).isTrue();
        assertThat(jdbc.queryForObject(
                "select dead_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, otherExhausted)).isEqualTo(otherDeadAtBeforeRelease);
        assertThat(deadState(liveLease)).isFalse();
        assertThat(jdbc.queryForObject("""
                select published_at is not null and dead_at is null and attempt_count = 1
                   and payload = '{"role":"ready"}'::jsonb
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, ready)).isTrue();
        PollResult third = dispatcher.pollOnce();
        assertThat(third.dead()).isZero();
        assertThat(third.claimed()).isZero();
        assertThat(delivered).containsExactly(ready);
    }

    @Test
    @Timeout(20)
    void concurrentReapersAndBoundedBatchesDoNotCorruptExhaustedEvents() throws Exception {
        UUID exhausted = append("{\"role\":\"once\"}");
        UUID published = append("{\"role\":\"published\"}");
        UUID alreadyDead = append("{\"role\":\"dead\"}");
        jdbc.update("update infrastructure.outbox_event set attempt_count = 12 where id = ?", exhausted);
        jdbc.update("update infrastructure.outbox_event set published_at = clock_timestamp() where id = ?", published);
        jdbc.update("""
                update infrastructure.outbox_event
                set dead_at = clock_timestamp(), last_error_code = 'DELIVERY_PERMANENT'
                where id = ?
                """, alreadyDead);
        var publishedAt = jdbc.queryForObject(
                "select published_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, published);
        var alreadyDeadAt = jdbc.queryForObject(
                "select dead_at from infrastructure.outbox_event where id = ?",
                java.time.OffsetDateTime.class, alreadyDead);
        List<UUID> delivered = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<PollResult> left = pool.submit(() -> pollWhenReleased(ready, start, delivered, "worker-r1-a"));
            Future<PollResult> right = pool.submit(() -> pollWhenReleased(ready, start, delivered, "worker-r1-b"));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int deadUpdates = left.get(10, TimeUnit.SECONDS).dead() + right.get(10, TimeUnit.SECONDS).dead();
            assertThat(deadUpdates).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(delivered).isEmpty();
        assertThat(jdbc.queryForObject("""
                select dead_at is not null and published_at is null and attempt_count = 12
                   and lease_token is null and payload = '{"role":"once"}'::jsonb
                   and last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS'
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, exhausted)).isTrue();
        assertThat(jdbc.queryForObject(
                "select published_at = ? and dead_at is null from infrastructure.outbox_event where id = ?",
                Boolean.class, publishedAt, published)).isTrue();
        assertThat(jdbc.queryForObject(
                "select dead_at = ? and last_error_code = 'DELIVERY_PERMANENT' from infrastructure.outbox_event where id = ?",
                Boolean.class, alreadyDeadAt, alreadyDead)).isTrue();
        assertThat(boundedPoller(message -> delivered.add(message.eventId()), 20, "worker-r1-c").pollOnce().dead()).isZero();

        List<UUID> batch = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID id = append("{\"n\":" + i + "}");
            jdbc.update("update infrastructure.outbox_event set attempt_count = 12 where id = ?", id);
            batch.add(id);
        }
        OutboxPoller limited = boundedPoller(message -> {
            throw new IllegalStateException("exhausted rows are not delivered");
        }, 2, "worker-batch");
        assertThat(limited.pollOnce().dead()).isEqualTo(2);
        assertThat(countDead(batch)).isEqualTo(2);
        assertThat(limited.pollOnce().dead()).isEqualTo(2);
        assertThat(countDead(batch)).isEqualTo(4);
        assertThat(limited.pollOnce().dead()).isEqualTo(1);
        assertThat(countDead(batch)).isEqualTo(5);
        assertThat(limited.pollOnce().dead()).isZero();
        assertThat(jdbc.queryForObject("""
                select bool_and(attempt_count = 12 and published_at is null and lease_token is null
                    and last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS')
                from infrastructure.outbox_event where id in (?, ?, ?, ?, ?)
                """, Boolean.class, batch.get(0), batch.get(1), batch.get(2), batch.get(3), batch.get(4))).isTrue();
    }

    @Test
    void obx26And27DisabledDispatchLeavesEventsUnpublishedAndInspectionOmitsPayload() {
        assertThat(context.getBeanNamesForType(OutboxDispatchService.class)).isEmpty();
        assertThat(context.getEnvironment().getProperty("app.outbox.dispatch.enabled", Boolean.class)).isFalse();
        UUID pending = append("{\"marker\":\"do-not-log-payload-marker\"}");
        UUID dead = append("{\"amount\":1}");
        jdbc.update("""
                update infrastructure.outbox_event
                set dead_at = clock_timestamp(), last_error_code = 'DELIVERY_PERMANENT'
                where id = ?
                """, dead);
        var backlog = inspection.backlog();
        assertThat(backlog.pending()).isEqualTo(1);
        assertThat(backlog.dead()).isEqualTo(1);
        assertThat(backlog.published()).isZero();
        assertThat(backlog.oldestPendingCreatedAt()).isNotNull();
        assertThat(inspection.deadEvents()).singleElement().satisfies(view -> {
            assertThat(view.id()).isEqualTo(dead);
            assertThat(view.lastErrorCode()).isEqualTo("DELIVERY_PERMANENT");
            assertThat(view.producer()).isEqualTo("pr003.test");
        });
        assertThat(JdbcOutboxInspection.BACKLOG_SQL).doesNotContain("payload");
        assertThat(JdbcOutboxInspection.DEAD_SQL).doesNotContain("payload");
        assertThat(jdbc.queryForObject(
                "select published_at is null from infrastructure.outbox_event where id = ?",
                Boolean.class, pending)).isTrue();
        assertThat(mappings.getHandlerMethods().keySet().stream().map(Object::toString).map(String::toLowerCase))
                .noneMatch(path -> path.contains("/outbox") || path.contains("/events") || path.contains("replay"));
    }

    private boolean writeCompeting(CountDownLatch ready, CountDownLatch start, UUID business, UUID eventId, UUID aggregate, String payload)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            return false;
        }
        try {
            commit(() -> {
                jdbc.update("insert into outbox_test.test_fixture_action (id, marker) values (?, ?)", business, "race");
                writer.append(event(eventId, null, aggregate, payload, null));
            });
            return true;
        } catch (OutboxEventConflictException ex) {
            return false;
        }
    }

    private List<UUID> claimConcurrently(UUID first, UUID second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<List<UUID>> left = pool.submit(() -> claimOne(ready, start, "worker-1"));
            Future<List<UUID>> right = pool.submit(() -> claimOne(ready, start, "worker-2"));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<UUID> ids = new ArrayList<>();
            ids.addAll(left.get(10, TimeUnit.SECONDS));
            ids.addAll(right.get(10, TimeUnit.SECONDS));
            assertThat(ids).containsExactlyInAnyOrder(first, second);
            return ids;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<UUID> claimOne(CountDownLatch ready, CountDownLatch start, String worker) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            return List.of();
        }
        return repository.claimBatch(1, worker, Duration.ofSeconds(30), 12).stream().map(ClaimedEvent::id).toList();
    }

    private UUID append(String payload) {
        UUID id = UUID.randomUUID();
        commit(() -> writer.append(event(id, null, id, payload, null)));
        return id;
    }

    private void commit(Runnable work) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> work.run());
    }

    private OutboxEventDraft event(UUID id, UUID organizationId, UUID aggregateId, String payload, UUID correlation) {
        return new OutboxEventDraft(
                id,
                organizationId,
                "pr003.test",
                "loyalty.operation",
                aggregateId,
                "loyalty.operation.completed",
                1,
                json.readTree(payload),
                correlation);
    }

    private int count(String table, UUID id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    private boolean leaseExpired(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select lease_until <= clock_timestamp() from infrastructure.outbox_event where id = ?",
                Boolean.class, id));
    }

    private boolean due(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select next_attempt_at <= clock_timestamp()
                   and (lease_until is null or lease_until <= clock_timestamp())
                from infrastructure.outbox_event where id = ?
                """, Boolean.class, id));
    }

    private PollResult pollWhenReleased(
            CountDownLatch ready, CountDownLatch start, List<UUID> delivered, String worker) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("reaper did not start");
        }
        long started = System.nanoTime();
        PollResult result = boundedPoller(message -> delivered.add(message.eventId()), 20, worker).pollOnce();
        if ((System.nanoTime() - started) / 1_000_000 >= 2_000) {
            throw new IllegalStateException("reaper waited on a row lock");
        }
        return result;
    }

    private boolean deadState(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select dead_at is not null from infrastructure.outbox_event where id = ?",
                Boolean.class, id));
    }

    private int countDead(List<UUID> ids) {
        return jdbc.queryForObject("""
                select count(*) from infrastructure.outbox_event
                where dead_at is not null and id in (?, ?, ?, ?, ?)
                """, Integer.class, ids.get(0), ids.get(1), ids.get(2), ids.get(3), ids.get(4));
    }

    private OutboxPoller boundedPoller(OutboxTransport transport, int batchSize, String workerId) {
        return new OutboxPoller(
                repository,
                transport,
                new OutboxDispatchSettings(batchSize, Duration.ofSeconds(30), 12, Duration.ofMillis(1), Duration.ofMillis(20), workerId),
                new SimpleMeterRegistry());
    }

    private OutboxPoller poller(OutboxTransport transport, Duration lease, Duration base, Duration cap, int maxAttempts) {
        return new OutboxPoller(
                repository,
                transport,
                new OutboxDispatchSettings(20, lease, maxAttempts, base, cap, "worker-test"),
                new SimpleMeterRegistry());
    }

    private final class DedupConsumer implements OutboxTransport {
        @Override
        public void deliver(OutboxMessage message) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            new TransactionTemplate(transactions).executeWithoutResult(status -> jdbc.update("""
                    with inserted as (
                        insert into outbox_test.processed_event (id) values (?)
                        on conflict do nothing
                        returning id
                    )
                    insert into outbox_test.business_effect (event_id, applied)
                    select id, 1 from inserted
                    """, message.eventId()));
        }
    }

    private static ListAppender<ILoggingEvent> attachLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(OutboxPoller.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachLogs(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(OutboxPoller.class);
        logger.detachAppender(appender);
    }

    private static String sha1(Path path) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(path));
        return HexFormat.of().formatHex(digest);
    }
}
