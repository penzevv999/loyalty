package dev.loyalty.platform.identity.membercontext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.loyalty.api.LoyaltyCommandService;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.api.StampPurchaseCommand;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.ContextUse;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.IssueContext;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.IssuedMemberContext;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.OpenChallenge;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.OpenedChallenge;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class MemberContextFoundationIT {

    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String V1 = "694df0e7cf1f34de7e6abd1b735b96abfcf45dada11dc48721d7142d4fbb71a0";
    private static final String V2 = "1c032e16cc32ba7dba5fe076f84c30bbe71d08aaa14adbae0a19df8879ca6093";
    private static final String V3 = "be4e6ec5442d94dc70b468b405860d36a4b50949d65427468cce90fdec7a4ec1";
    private static final String V4 = "4825b474a958c53a8c5eaee0df0024f06e15b9c55f228312bacfcb91470c89d7";
    private static final SecurityTtlPolicy POLICY = new SecurityTtlPolicy(Duration.ofSeconds(40), Duration.ofSeconds(70));

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    DataSource dataSource;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    Flyway flyway;

    @Autowired
    ApplicationContext applicationContext;

    @Autowired
    MemberContextIssuer productionIssuer;

    @Autowired
    StaffIdentityService sessions;

    @Autowired
    LoyaltyCommandService loyalty;

    Ed25519TestHolderProofVerifier holder;
    MemberContextIssuer proofs;

    @BeforeEach
    void isolatedHolder() {
        holder = Ed25519TestHolderProofVerifier.generate();
        proofs = new MemberContextIssuer(jdbcClient, transactions, holder);
    }

    @Test
    void migrationAppliesOnceAndPreservesAcceptedChecksums() throws Exception {
        String version = jdbc.queryForObject("select version()", String.class);
        System.out.println("PR006_B1_PG_VERSION " + version);
        assertThat(version).contains("PostgreSQL 17");
        assertThat(jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        int history = jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class);
        flyway.migrate();
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class)).isEqualTo(history);
        assertThat(sha256(Path.of("src/main/resources/db/migration/V1__bootstrap.sql"))).isEqualTo(V1);
        assertThat(sha256(Path.of("src/main/resources/db/migration/V2__identity_organizations_customers.sql"))).isEqualTo(V2);
        assertThat(sha256(Path.of("src/main/resources/db/migration/V3__infrastructure_outbox.sql"))).isEqualTo(V3);
        assertThat(sha256(Path.of("src/main/resources/db/migration/V4__loyalty_engine.sql"))).isEqualTo(V4);
        assertThat(Files.readString(Path.of("src/main/resources/db/migration/V5__identity_membership_security.sql")))
                .doesNotContain("loyalty.operation")
                .doesNotContain("on delete cascade");
    }

    @Test
    void schemaRejectsCrossTenantReferencesAndDuplicateLiveContexts() {
        Shop first = shop();
        Shop second = shop();
        UUID credential = credential(first);
        UUID session = session(first).sessionId();
        byte[] hash = sha256("unique-token".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThatThrownBy(() -> jdbc.update("""
                insert into identity.membership_credential (
                    credential_id, organization_id, membership_id, key_algorithm, verification_key, epoch, status)
                values (?, ?, ?, 'Ed25519', ?, 1, 'ACTIVE')
                """, UUID.randomUUID(), first.org(), second.membership(), holder.publicKey()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertContext(first.org(), second.location(), first.membership(), first.staff(), session, credential, hash))
                .isInstanceOf(DataIntegrityViolationException.class);

        byte[] live = sha256("live-a".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        insertContext(first.org(), first.location(), first.membership(), first.staff(), session, credential, live);
        assertThatThrownBy(() -> insertContext(
                first.org(), first.location(), first.membership(), first.staff(), session, credential,
                sha256("live-b".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("""
                update identity.member_context set revoked_at = clock_timestamp()
                where staff_session_id = ? and membership_id = ? and revoked_at is null
                """, session, first.membership());
        insertContext(first.org(), first.location(), first.membership(), first.staff(), session, credential,
                sha256("live-c".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        byte[] sharedNonce = sha256("same-nonce".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
                insert into identity.credential_challenge (
                    challenge_id, nonce_sha256, organization_id, membership_id, credential_id, credential_epoch,
                    purpose, issued_at, expires_at)
                values (?, ?, ?, ?, ?, 1, 'PRESENT_MEMBERSHIP', clock_timestamp(), clock_timestamp() + interval '1 minute')
                """, UUID.randomUUID(), sharedNonce, first.org(), first.membership(), credential);
        assertThatThrownBy(() -> jdbc.update("""
                insert into identity.credential_challenge (
                    challenge_id, nonce_sha256, organization_id, membership_id, credential_id, credential_epoch,
                    purpose, issued_at, expires_at)
                values (?, ?, ?, ?, ?, 1, 'PRESENT_MEMBERSHIP', clock_timestamp(), clock_timestamp() + interval '1 minute')
                """, UUID.randomUUID(), sharedNonce, first.org(), first.membership(), credential))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(textColumns()).noneMatch(name -> name.equals("nonce") || name.equals("token") || name.equals("proof")
                || name.contains("private") || name.contains("secret"));
    }

    @Test
    void productionVerifierDeniesAndTestVerifierIsNotTheApplicationBean() throws Exception {
        Shop shop = shop();
        Prepared proof = prepare(shop, credential(shop));
        Financial before = financial();

        assertThat(applicationContext.getBeansOfType(HolderProofVerifier.class).values())
                .allMatch(FailClosedHolderProofVerifier.class::isInstance);
        assertThatThrownBy(() -> productionIssuer.issue(proof.command(), POLICY))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(consumed(proof.opened().challengeId())).isFalse();
        assertThat(liveContexts(shop)).isZero();
        assertThat(financial()).isEqualTo(before);
        assertThat(Files.walk(Path.of("src/main"))
                .filter(Files::isRegularFile)
                .map(path -> {
                    try {
                        return Files.readString(path);
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                })
                .noneMatch(source -> source.contains("Ed25519TestHolderProofVerifier")));
    }

    @Test
    void validTestProofIssuesContextAndRejectsMembershipUuidAsProof() {
        Shop shop = shop();
        UUID credential = credential(shop);
        Prepared proof = prepare(shop, credential);
        Financial before = financial();

        IssuedMemberContext issued = proofs.issue(proof.command(), POLICY);

        assertThat(issued.token()).isNotBlank();
        assertThat(issued.toString()).doesNotContain(issued.token());
        proofs.requireUsable(use(shop, issued.token()));
        assertThat(storedHash(issued.contextId())).isEqualTo(OpaqueTokens.sha256(issued.token()).orElseThrow());
        assertThat(financial()).isEqualTo(before);

        Prepared uuid = prepare(shop, credential);
        byte[] membershipBytes = shop.membership().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThatThrownBy(() -> proofs.issue(command(shop, uuid.opened(), membershipBytes), POLICY))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(consumed(uuid.opened().challengeId())).isFalse();
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    void replayOfConsumedChallengeDoesNotConsumeSibling() {
        Shop shop = shop();
        UUID credential = credential(shop);
        Prepared first = prepare(shop, credential);
        proofs.issue(first.command(), POLICY);
        Prepared second = prepare(shop, credential);
        int contexts = contextCount(shop);
        Financial before = financial();

        assertThatThrownBy(() -> proofs.issue(first.command(), POLICY)).isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.issue(new IssueContext(
                principal(shop), shop.org(), shop.location(), shop.membership(),
                second.opened().challengeId(), MemberContextIssuer.PURPOSE,
                first.opened().nonce(), first.proof()), POLICY)).isInstanceOf(MemberContextDenied.class);

        assertThat(consumed(first.opened().challengeId())).isTrue();
        assertThat(consumed(second.opened().challengeId())).isFalse();
        assertThat(contextCount(shop)).isEqualTo(contexts);
        assertThat(liveContexts(shop)).isEqualTo(1);
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(60)
    void concurrentClaimOfOneChallengeHasOneWinner() throws Exception {
        Shop shop = shop();
        Prepared proof = prepare(shop, credential(shop));
        Financial before = financial();
        try (RowLock lock = new RowLock(shop.sessionId())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<IssuedMemberContext> left = pool.submit(() -> proofs.issue(proof.command(), POLICY));
                Future<IssuedMemberContext> right = pool.submit(() -> proofs.issue(proof.command(), POLICY));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(lock.pid()).isEmpty(), () -> blockers().toString());
                lock.release();
                List<Object> results = settle(left, right);
                assertThat(results.stream().filter(IssuedMemberContext.class::isInstance)).hasSize(1);
                assertThat(results.stream().filter(MemberContextDenied.class::isInstance)).hasSize(1);
                assertThat(consumed(proof.opened().challengeId())).isTrue();
                assertThat(liveContexts(shop)).isEqualTo(1);
                assertThat(financial()).isEqualTo(before);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void failedIssuanceRollsBackClaimAndPreviousContext() {
        Shop shop = shop();
        UUID credential = credential(shop);
        long epochBefore = 1;
        IssuedMemberContext existing = proofs.issue(prepare(shop, credential).command(), POLICY);
        Prepared next = prepare(shop, credential);
        Financial before = financial();
        AtomicReference<Boolean> revokeWasVisible = new AtomicReference<>();

        assertThatThrownBy(() -> proofs.issue(next.command(), POLICY, () -> { }, () -> {
            revokeWasVisible.set(jdbc.queryForObject("""
                    select revoked_at is not null from identity.member_context where id = ?
                    """, Boolean.class, existing.contextId()));
            Integer inserted = jdbc.queryForObject("""
                    select count(*) from identity.member_context
                    where staff_session_id = ? and id <> ?
                    """, Integer.class, shop.sessionId(), existing.contextId());
            assertThat(revokeWasVisible.get()).isTrue();
            assertThat(inserted).isZero();
            throw new IllegalStateException("failure after context revoke");
        })).isInstanceOf(MemberContextDenied.class);

        assertThat(revokeWasVisible.get()).isTrue();
        assertThat(consumed(next.opened().challengeId())).isFalse();
        assertThat(revoked(existing.contextId())).isFalse();
        assertThat(contextCount(shop)).isEqualTo(1);
        assertThat(liveContexts(shop)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select epoch from identity.membership_credential where credential_id = ?",
                Long.class, credential)).isEqualTo(epochBefore);
        assertThat(jdbc.queryForObject(
                "select status from identity.membership_credential where credential_id = ?",
                String.class, credential)).isEqualTo("ACTIVE");
        assertThat(financial()).isEqualTo(before);
        proofs.requireUsable(use(shop, existing.token()));
    }

    @Test
    @Timeout(20)
    void ambientTransactionIsRejectedBeforeSecurityLocks() throws Exception {
        Shop shop = shop();
        UUID credentialId = credential(shop);
        IssuedMemberContext issued = proofs.issue(prepare(shop, credentialId).command(), POLICY);
        Prepared pending = prepare(shop, credentialId);
        int challenges = jdbc.queryForObject("select count(*) from identity.credential_challenge", Integer.class);
        int contexts = jdbc.queryForObject("select count(*) from identity.member_context", Integer.class);
        TransactionTemplate outer = new TransactionTemplate(transactions);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (RowLock sessionLock = new RowLock(shop.sessionId())) {
            Future<?> attempt = pool.submit(() -> outer.executeWithoutResult(status -> {
                assertThatThrownBy(() -> proofs.openChallenge(new OpenChallenge(
                        principal(shop), shop.org(), shop.location(), shop.membership(), credentialId,
                        MemberContextIssuer.PURPOSE), POLICY)).isInstanceOf(MemberContextDenied.class);
                assertThatThrownBy(() -> proofs.issue(pending.command(), POLICY))
                        .isInstanceOf(MemberContextDenied.class);
                assertThatThrownBy(() -> proofs.requireUsable(use(shop, issued.token())))
                        .isInstanceOf(MemberContextDenied.class);
                assertThatThrownBy(() -> proofs.rotate(credentialId)).isInstanceOf(MemberContextDenied.class);
            }));
            attempt.get(5, TimeUnit.SECONDS);
            sessionLock.release();
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select count(*) from identity.credential_challenge", Integer.class))
                .isEqualTo(challenges);
        assertThat(jdbc.queryForObject("select count(*) from identity.member_context", Integer.class))
                .isEqualTo(contexts);
        assertThat(consumed(pending.opened().challengeId())).isFalse();
        assertThat(jdbc.queryForObject(
                "select epoch from identity.membership_credential where credential_id = ?", Long.class, credentialId))
                .isEqualTo(1L);
        proofs.requireUsable(use(shop, issued.token()));
    }

    @Test
    @Timeout(20)
    void ambientRotateCannotInvertLockOrderWithOpenChallenge() throws Exception {
        Shop shop = shop();
        UUID credentialId = credential(shop);
        CountDownLatch insideOuter = new CountDownLatch(1);
        CountDownLatch challengeFinished = new CountDownLatch(1);
        TransactionTemplate outer = new TransactionTemplate(transactions);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> ambient = pool.submit(() -> outer.executeWithoutResult(status -> {
                assertThatThrownBy(() -> proofs.rotate(credentialId)).isInstanceOf(MemberContextDenied.class);
                insideOuter.countDown();
                await(challengeFinished);
                assertThatThrownBy(() -> proofs.openChallenge(new OpenChallenge(
                        principal(shop), shop.org(), shop.location(), shop.membership(), credentialId,
                        MemberContextIssuer.PURPOSE), POLICY)).isInstanceOf(MemberContextDenied.class);
            }));
            assertThat(insideOuter.await(10, TimeUnit.SECONDS)).isTrue();
            OpenedChallenge opened = proofs.openChallenge(new OpenChallenge(
                    principal(shop), shop.org(), shop.location(), shop.membership(), credentialId,
                    MemberContextIssuer.PURPOSE), POLICY);
            assertThat(opened.challengeId()).isNotNull();
            challengeFinished.countDown();
            ambient.get(10, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject(
                    "select epoch from identity.membership_credential where credential_id = ?",
                    Long.class, credentialId)).isEqualTo(1L);
        } finally {
            challengeFinished.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void nonemptyFinancialSnapshotsStayUnchangedAndDetectRowMutations() {
        Shop points = shop();
        Shop stamps = shop();
        program(points.org(), "POINTS",
                "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}");
        program(stamps.org(), "STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":1}");
        loyalty.recordPointsPurchase(new PointsPurchaseCommand(
                points.org(), points.location(), points.membership(), points.staff(), "points-seed-1", 100_000, 0));
        loyalty.recordStampPurchase(new StampPurchaseCommand(
                stamps.org(), stamps.location(), stamps.membership(), stamps.staff(), "stamps-seed-1", 5_000, 1));
        Financial baseline = financial();
        assertThat(baseline.accounts()).contains(points.org().toString()).contains(stamps.org().toString());
        assertThat(baseline.lots()).contains(points.org().toString()).isNotEqualTo("[]");
        assertThat(baseline.cycles()).contains(stamps.org().toString()).isNotEqualTo("[]");
        assertThat(baseline.rewards()).contains(stamps.org().toString()).isNotEqualTo("[]");
        assertThat(baseline.ledger()).isNotEqualTo("[]");
        assertThat(baseline.operations()).contains("request_hash").isNotEqualTo("[]");
        assertThat(baseline.outbox()).contains(points.org().toString()).contains(stamps.org().toString());

        UUID credentialId = credential(points);
        assertThatThrownBy(() -> productionIssuer.issue(prepare(points, credentialId).command(), POLICY))
                .isInstanceOf(MemberContextDenied.class);
        proofs.issue(prepare(points, credentialId).command(), POLICY);
        assertThat(financial()).isEqualTo(baseline);

        Map<String, Object> account = jdbc.queryForMap("""
                select id, organization_id, membership_id from loyalty.account
                where organization_id = ? and asset_type = 'POINTS'
                """, points.org());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("update loyalty.account set balance = balance + 1 where id = ?", account.get("id"));
            Financial updated = financial();
            assertThat(updated).isNotEqualTo(baseline);
            UUID operationId = UUID.randomUUID();
            jdbc.update("""
                    insert into loyalty.operation (
                        id, organization_id, membership_id, kind, status, request_hash, response_snapshot)
                    values (?, ?, ?, 'ADJUST', 'PENDING', decode('aa', 'hex'), null)
                    """, operationId, account.get("organization_id"), account.get("membership_id"));
            Financial inserted = financial();
            assertThat(inserted).isNotEqualTo(updated);
            assertThat(inserted.operations()).contains("\\xaa");
            assertThat(inserted.operations()).contains("\"response_snapshot\": null");
            jdbc.update("""
                    update loyalty.operation
                    set response_snapshot = '{"b":1,"a":2}'::jsonb
                    where id = ? and status = 'PENDING'
                    """, operationId);
            Financial changedJson = financial();
            assertThat(changedJson).isNotEqualTo(inserted);
            jdbc.update("""
                    update loyalty.operation
                    set response_snapshot = '{"a":2,"b":1}'::jsonb
                    where id = ? and status = 'PENDING'
                    """, operationId);
            assertThat(financial()).isEqualTo(changedJson);
            jdbc.update("delete from loyalty.operation where id = ? and status = 'PENDING'", operationId);
            assertThat(financial()).isEqualTo(updated);
            status.setRollbackOnly();
        });
        assertThat(financial()).isEqualTo(baseline);
    }

    @Test
    void sameStaffSecondSessionCannotUseTheFirstContext() {
        Shop shop = shop();
        LiveSession other = session(shop.staff());
        IssuedMemberContext issued = proofs.issue(prepare(shop, credential(shop)).command(), POLICY);
        Financial before = financial();

        assertThat(jdbc.queryForObject("""
                select count(*) from identity.staff_session
                where staff_user_id = ? and revoked_at is null and expires_at > clock_timestamp()
                """, Integer.class, shop.staff())).isEqualTo(2);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                new StaffPrincipal(shop.staff(), other.sessionId()),
                shop.org(), shop.location(), shop.membership(), issued.token())))
                .isInstanceOf(MemberContextDenied.class);
        proofs.requireUsable(use(shop, issued.token()));
        assertThat(jdbc.queryForObject("""
                select count(*) from identity.staff_session
                where id in (?, ?) and revoked_at is null and expires_at > clock_timestamp()
                """, Integer.class, shop.sessionId(), other.sessionId())).isEqualTo(2);
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(60)
    void concurrentFirstIssuanceLeavesOneLiveContext() throws Exception {
        Shop shop = shop();
        UUID credential = credential(shop);
        Prepared leftProof = prepare(shop, credential);
        Prepared rightProof = prepare(shop, credential);
        try (RowLock lock = new RowLock(shop.sessionId())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<IssuedMemberContext> left = pool.submit(() -> proofs.issue(leftProof.command(), POLICY));
                Future<IssuedMemberContext> right = pool.submit(() -> proofs.issue(rightProof.command(), POLICY));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(lock.pid()).isEmpty(), () -> blockers().toString());
                lock.release();
                List<Object> results = settle(left, right);
                assertThat(results.stream().filter(IssuedMemberContext.class::isInstance)).hasSize(2);
                assertThat(liveContexts(shop)).isEqualTo(1);
                assertThat(consumed(leftProof.opened().challengeId())).isTrue();
                assertThat(consumed(rightProof.opened().challengeId())).isTrue();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(60)
    void concurrentRenewalKeepsOnlyTheLastLiveContext() throws Exception {
        Shop shop = shop();
        UUID credential = credential(shop);
        proofs.issue(prepare(shop, credential).command(), POLICY);
        Prepared leftProof = prepare(shop, credential);
        Prepared rightProof = prepare(shop, credential);
        try (RowLock lock = new RowLock(shop.sessionId())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<IssuedMemberContext> left = pool.submit(() -> proofs.issue(leftProof.command(), POLICY));
                Future<IssuedMemberContext> right = pool.submit(() -> proofs.issue(rightProof.command(), POLICY));
                waitUntil(() -> blockers().size() >= 2 && !blockedBy(lock.pid()).isEmpty(), () -> blockers().toString());
                lock.release();
                List<IssuedMemberContext> issued = settle(left, right).stream()
                        .map(IssuedMemberContext.class::cast)
                        .toList();
                assertThat(issued).hasSize(2);
                assertThat(liveContexts(shop)).isEqualTo(1);
                long live = issued.stream().filter(item -> !revoked(item.contextId())).count();
                assertThat(live).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void rotatedEpochRejectsOldContextWhileNewEpochCanIssue() {
        Shop shop = shop();
        UUID credential = credential(shop);
        IssuedMemberContext old = proofs.issue(prepare(shop, credential).command(), POLICY);
        proofs.requireUsable(use(shop, old.token()));

        long epoch = proofs.rotate(credential);

        assertThat(epoch).isEqualTo(2);
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, old.token()))).isInstanceOf(MemberContextDenied.class);
        IssuedMemberContext renewed = proofs.issue(prepare(shop, credential).command(), POLICY);
        assertThat(renewed.credentialEpoch()).isEqualTo(2);
        proofs.requireUsable(use(shop, renewed.token()));
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, old.token()))).isInstanceOf(MemberContextDenied.class);
        assertThat(jdbc.queryForObject(
                "select status from identity.membership_credential where credential_id = ?", String.class, credential))
                .isEqualTo("ACTIVE");
    }

    @Test
    @Timeout(60)
    void logoutCommitOrdersRejectLaterUseWithoutDeletingContext() throws Exception {
        Shop first = shop();
        Prepared blocked = prepare(first, credential(first));
        try (RowLock lock = new RowLock(first.sessionId())) {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> logout = pool.submit(() -> sessions.logout(first.token()));
                waitUntil(() -> !blockedBy(lock.pid()).isEmpty(), () -> blockers().toString());
                lock.release();
                logout.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
        assertThatThrownBy(() -> proofs.issue(blocked.command(), POLICY)).isInstanceOf(MemberContextDenied.class);
        assertThat(contextCount(first)).isZero();

        Shop second = shop();
        UUID credential = credential(second);
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Integer> issuerPid = new AtomicReference<>();
        Prepared proof = prepare(second, credential);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<IssuedMemberContext> issued = pool.submit(() -> proofs.issue(proof.command(), POLICY, () -> {
                issuerPid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                holding.countDown();
                await(release);
            }));
            assertThat(holding.await(20, TimeUnit.SECONDS)).isTrue();
            Future<?> logout = pool.submit(() -> sessions.logout(second.token()));
            waitUntil(() -> !blockedBy(issuerPid.get()).isEmpty(), () -> blockers().toString());
            release.countDown();
            IssuedMemberContext context = issued.get(20, TimeUnit.SECONDS);
            logout.get(20, TimeUnit.SECONDS);
            assertThat(contextCount(second)).isEqualTo(1);
            assertThat(revoked(context.contextId())).isFalse();
            assertThatThrownBy(() -> proofs.requireUsable(use(second, context.token()))).isInstanceOf(MemberContextDenied.class);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void checkpointRejectsCrossSessionStaffLocationAndTenant() {
        Shop shop = shop();
        Shop other = shop();
        IssuedMemberContext issued = proofs.issue(prepare(shop, credential(shop)).command(), POLICY);
        UUID secondLocation = location(shop);
        assign(shop, secondLocation);

        assertThatThrownBy(() -> proofs.requireUsable(use(other, issued.token()))).isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                new StaffPrincipal(other.staff(), shop.sessionId()), shop.org(), shop.location(), shop.membership(), issued.token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                principal(shop), shop.org(), secondLocation, shop.membership(), issued.token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                principal(shop), other.org(), shop.location(), shop.membership(), issued.token())))
                .isInstanceOf(MemberContextDenied.class);
        proofs.requireUsable(use(shop, issued.token()));
    }

    @Test
    @Timeout(40)
    void expiryUsesDatabaseTimeAndReplacementRevokesExpiredRows() throws Exception {
        Shop shop = shop();
        UUID credential = credential(shop);
        Prepared expiredChallenge = prepare(shop, credential);
        jdbc.update("""
                update identity.credential_challenge
                set issued_at = clock_timestamp() - interval '2 minutes',
                    expires_at = clock_timestamp() - interval '1 minute'
                where challenge_id = ?
                """, expiredChallenge.opened().challengeId());
        assertThatThrownBy(() -> proofs.issue(expiredChallenge.command(), POLICY)).isInstanceOf(MemberContextDenied.class);
        assertThat(consumed(expiredChallenge.opened().challengeId())).isFalse();

        IssuedMemberContext expiredContext = proofs.issue(prepare(shop, credential).command(), POLICY);
        jdbc.update("""
                update identity.member_context
                set issued_at = clock_timestamp() - interval '2 minutes',
                    expires_at = clock_timestamp() - interval '1 minute'
                where id = ?
                """, expiredContext.contextId());
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, expiredContext.token()))).isInstanceOf(MemberContextDenied.class);
        IssuedMemberContext replacement = proofs.issue(prepare(shop, credential).command(), POLICY);
        assertThat(revoked(expiredContext.contextId())).isTrue();
        assertThat(revoked(replacement.contextId())).isFalse();
        proofs.requireUsable(use(shop, replacement.token()));

        SecurityTtlPolicy brief = new SecurityTtlPolicy(Duration.ofSeconds(4), Duration.ofSeconds(10));
        Shop timed = shop();
        Prepared waiting = prepare(timed, credential(timed), brief);
        try (RowLock lock = new RowLock(timed.sessionId())) {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<IssuedMemberContext> attempt = pool.submit(() -> proofs.issue(waiting.command(), brief));
                waitUntil(() -> !blockedBy(lock.pid()).isEmpty(), () -> blockers().toString());
                waitUntil(() -> jdbc.queryForObject("""
                        select case when clock_timestamp() > expires_at then 1 else 0 end
                        from identity.credential_challenge where challenge_id = ?
                        """, Integer.class, waiting.opened().challengeId()) == 1, () -> "challenge did not expire");
                lock.release();
                assertThat(unwrap(attempt)).isInstanceOf(MemberContextDenied.class);
                assertThat(consumed(waiting.opened().challengeId())).isFalse();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void revokedBaristaRoleDeniesCheckpointWithoutFinancialChange() {
        Shop shop = shop();
        IssuedMemberContext issued = proofs.issue(prepare(shop, credential(shop)).command(), POLICY);
        Financial before = nonemptyFinancial();
        jdbc.update("""
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                """, shop.org(), shop.staff());

        assertThatThrownBy(() -> proofs.requireUsable(use(shop, issued.token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(financial()).isEqualTo(before);
        assertThat(before.ledger()).isNotEqualTo("[]");
        assertThat(before.accounts()).isNotEqualTo("[]");
        assertThat(before.lots()).isNotEqualTo("[]");
        assertThat(before.cycles()).isNotEqualTo("[]");
        assertThat(before.rewards()).isNotEqualTo("[]");
        assertThat(before.operations()).isNotEqualTo("[]");
        assertThat(before.outbox()).isNotEqualTo("[]");
    }

    @Test
    void authorizedCheckpointAcceptsOnlyTheBoundLiveContext() {
        String version = jdbc.queryForObject("select version()", String.class);
        System.out.println("PR006_B2_PG_VERSION " + version);
        assertThat(version).contains("PostgreSQL 17");
        Shop shop = shop();
        IssuedMemberContext issued = proofs.issue(prepare(shop, credential(shop)).command(), POLICY);
        Financial before = nonemptyFinancial();

        proofs.requireUsable(use(shop, issued.token()));

        assertThat(financial()).isEqualTo(before);
    }

    @Test
    void revokedAssignmentDisabledStaffAndInactiveTenantStateDenyCheckpoint() {
        IssuedContext revokedAssignment = issuedShop();
        jdbc.update("""
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and location_id = ?
                """, revokedAssignment.shop().org(), revokedAssignment.shop().staff(), revokedAssignment.shop().location());
        deny(revokedAssignment);

        IssuedContext disabled = issuedShop();
        jdbc.update("update identity.staff_user set status = 'DISABLED' where id = ?", disabled.shop().staff());
        deny(disabled);

        IssuedContext suspended = issuedShop();
        jdbc.update("""
                update organizations.organization
                set approval_status = 'SUSPENDED', updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, suspended.shop().org());
        deny(suspended);

        IssuedContext archived = issuedShop();
        jdbc.update("""
                update organizations.location
                set lifecycle_status = 'ARCHIVED', archived_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, archived.shop().location());
        deny(archived);

        IssuedContext frozen = issuedShop();
        jdbc.update("""
                update customers.membership
                set state = 'FROZEN', frozen_at = clock_timestamp(), freeze_reason = 'SECURITY'
                where id = ?
                """, frozen.shop().membership());
        deny(frozen);

        IssuedContext anonymized = issuedShop();
        UUID customerId = jdbc.queryForObject(
                "select customer_id from customers.membership where id = ?", UUID.class, anonymized.shop().membership());
        jdbc.update("""
                update customers.customer
                set status = 'ANONYMIZED', phone_lookup_hmac = null, phone_ciphertext = null,
                    phone_crypto_key_version = null, display_name = null, updated_at = clock_timestamp()
                where id = ?
                """, customerId);
        deny(anonymized);
    }

    @Test
    void logoutCredentialAndContextFailuresDenyCheckpoint() {
        IssuedContext loggedOut = issuedShop();
        sessions.logout(loggedOut.shop().token());
        deny(loggedOut);

        IssuedContext rotated = issuedShop();
        assertThat(proofs.rotate(rotated.credentialId())).isEqualTo(2L);
        deny(rotated);

        IssuedContext revokedCredential = issuedShop();
        jdbc.update("""
                update identity.membership_credential
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where credential_id = ?
                """, revokedCredential.credentialId());
        deny(revokedCredential);

        IssuedContext expired = issuedShop();
        jdbc.update("""
                update identity.member_context
                set issued_at = clock_timestamp() - interval '2 seconds',
                    expires_at = clock_timestamp() - interval '1 second'
                where id = ?
                """, expired.issued().contextId());
        deny(expired);

        IssuedContext revokedContext = issuedShop();
        jdbc.update("""
                update identity.member_context set revoked_at = clock_timestamp() where id = ?
                """, revokedContext.issued().contextId());
        deny(revokedContext);
    }

    @Test
    void wrongSessionTokenTenantAndLocationDenyCheckpoint() {
        IssuedContext issued = issuedShop();
        Shop shop = issued.shop();
        LiveSession otherSession = session(shop.staff());
        Financial before = nonemptyFinancial();

        proofs.requireUsable(use(shop, issued.issued().token()));
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                new StaffPrincipal(shop.staff(), otherSession.sessionId()),
                shop.org(), shop.location(), shop.membership(), issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                new StaffPrincipal(issuedShop().shop().staff(), shop.sessionId()),
                shop.org(), shop.location(), shop.membership(), issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);

        Shop otherTenant = shop();
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                principal(shop), otherTenant.org(), otherTenant.location(), otherTenant.membership(),
                issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);
        UUID otherLocation = location(shop);
        assign(shop, otherLocation);
        assertThatThrownBy(() -> proofs.requireUsable(new ContextUse(
                principal(shop), shop.org(), otherLocation, shop.membership(), issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, OpaqueTokens.generate())))
                .isInstanceOf(MemberContextDenied.class);
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, shop.membership().toString())))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    void checkpointWaitsForLogoutCredentialContextRoleAndAssignmentCommits() throws Exception {
        IssuedContext loggedOut = issuedShop();
        Financial before = nonemptyFinancial();
        commitWhileBlocked(
                "select id from identity.staff_session where id = ? for update",
                "update identity.staff_session set revoked_at = clock_timestamp() where id = ? and revoked_at is null",
                new UUID[] {loggedOut.shop().sessionId()},
                () -> proofs.requireUsable(use(loggedOut.shop(), loggedOut.issued().token())));

        IssuedContext rotated = issuedShop();
        commitWhileBlocked(
                "select credential_id from identity.membership_credential where credential_id = ? for update",
                """
                update identity.membership_credential
                set epoch = epoch + 1, updated_at = clock_timestamp()
                where credential_id = ? and status = 'ACTIVE'
                """,
                new UUID[] {rotated.credentialId()},
                () -> proofs.requireUsable(use(rotated.shop(), rotated.issued().token())));

        IssuedContext revokedContext = issuedShop();
        commitWhileBlocked(
                "select id from identity.member_context where id = ? for update",
                "update identity.member_context set revoked_at = clock_timestamp() where id = ? and revoked_at is null",
                new UUID[] {revokedContext.issued().contextId()},
                () -> proofs.requireUsable(use(revokedContext.shop(), revokedContext.issued().token())));

        IssuedContext revokedRole = issuedShop();
        commitWhileBlocked(
                """
                select staff_user_id from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA' for update
                """,
                """
                update organizations.staff_role
                set status = 'REVOKED', revoked_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA' and status = 'ACTIVE'
                """,
                new UUID[] {revokedRole.shop().org(), revokedRole.shop().staff()},
                () -> proofs.requireUsable(use(revokedRole.shop(), revokedRole.issued().token())));

        IssuedContext revokedAssignment = issuedShop();
        commitWhileBlocked(
                """
                select staff_user_id from organizations.location_assignment
                where organization_id = ? and staff_user_id = ? and location_id = ? for update
                """,
                """
                update organizations.location_assignment
                set status = 'INACTIVE', deactivated_at = clock_timestamp()
                where organization_id = ? and staff_user_id = ? and location_id = ? and status = 'ACTIVE'
                """,
                new UUID[] {
                    revokedAssignment.shop().org(), revokedAssignment.shop().staff(), revokedAssignment.shop().location()
                },
                () -> proofs.requireUsable(use(revokedAssignment.shop(), revokedAssignment.issued().token())));
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(60)
    void adminGrantKeyShareDoesNotDeadlockWithCheckpointOpenOrIssue() throws Exception {
        IssuedContext issued = issuedShop();
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'ADMIN', 'ACTIVE')
                """, issued.shop().org(), issued.shop().staff());
        Financial before = nonemptyFinancial();
        Shop shop = issued.shop();

        overlapGrant(shop, () -> proofs.requireUsable(use(shop, issued.issued().token())));
        proofs.requireUsable(use(shop, issued.issued().token()));

        int challenges = jdbc.queryForObject("select count(*) from identity.credential_challenge", Integer.class);
        overlapGrant(shop, () -> {
            OpenedChallenge opened = proofs.openChallenge(new OpenChallenge(
                    principal(shop), shop.org(), shop.location(), shop.membership(),
                    issued.credentialId(), MemberContextIssuer.PURPOSE), POLICY);
            assertThat(opened.challengeId()).isNotNull();
        });
        assertThat(jdbc.queryForObject("select count(*) from identity.credential_challenge", Integer.class))
                .isEqualTo(challenges + 1);

        Prepared renewal = prepare(shop, issued.credentialId());
        overlapGrant(shop, () -> proofs.issue(renewal.command(), POLICY));
        assertThat(liveContexts(shop)).isEqualTo(1);
        assertThat(revoked(issued.issued().contextId())).isTrue();
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(40)
    void competingCheckpointsSerializeOnOneSession() throws Exception {
        IssuedContext issued = issuedShop();
        Financial before = nonemptyFinancial();
        Runnable checkpoint = () -> proofs.requireUsable(use(issued.shop(), issued.issued().token()));
        try (Connection role = dataSource.getConnection()) {
            role.setAutoCommit(false);
            int rolePid = backendPid(role);
            bind(role, """
                    select staff_user_id from organizations.staff_role
                    where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                    for update
                    """, new UUID[] {issued.shop().org(), issued.shop().staff()});
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = pool.submit(checkpoint);
                AtomicReference<Integer> holderRef = new AtomicReference<>();
                waitUntil(() -> {
                    List<Integer> waiting = jdbc.queryForList("""
                            select pid from pg_stat_activity
                            where query like '%staff_role%for share%'
                              and ? = any(pg_blocking_pids(pid))
                            """, Integer.class, rolePid);
                    if (waiting.size() == 1) {
                        holderRef.set(waiting.get(0));
                        return true;
                    }
                    return false;
                }, () -> blockers().toString());
                int holder = holderRef.get();
                assertKeyShareCompatible(holder, issued.shop().sessionId());
                Future<?> second = pool.submit(checkpoint);
                waitUntil(() -> jdbc.queryForObject("""
                        select count(*) from pg_stat_activity
                        where query like '%for no key update%'
                          and ? = any(pg_blocking_pids(pid))
                        """, Integer.class, holder) == 1, () -> blockers().toString());
                assertThat(jdbc.queryForObject("""
                        select query from pg_stat_activity
                        where query like '%for no key update%' and ? = any(pg_blocking_pids(pid))
                        """, String.class, holder)).contains("for no key update");
                assertThat(tupleModes(holder, "staff_session")).noneMatch(mode -> mode.contains("AccessExclusiveLock"));
                role.commit();
                assertThat(outcomeOf(first)).isNull();
                assertThat(outcomeOf(second)).isNull();
            } finally {
                pool.shutdownNow();
            }
        }
        proofs.requireUsable(use(issued.shop(), issued.issued().token()));
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(40)
    void logoutAndSessionKeyChangesWaitForMemberContextLock() throws Exception {
        IssuedContext issued = issuedShop();
        Financial before = nonemptyFinancial();
        Shop shop = issued.shop();
        UUID sessionId = shop.sessionId();
        try (Connection role = dataSource.getConnection()) {
            role.setAutoCommit(false);
            int rolePid = backendPid(role);
            bind(role, """
                    select staff_user_id from organizations.staff_role
                    where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                    for update
                    """, new UUID[] {shop.org(), shop.staff()});
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> checkpoint = pool.submit(() -> proofs.requireUsable(use(shop, issued.issued().token())));
                waitUntil(() -> !blockedBy(rolePid).isEmpty(), () -> blockers().toString());
                int holder = waiterPid(rolePid);
                assertKeyShareCompatible(holder, sessionId);
                assertMutationBlocked(holder, "delete from identity.staff_session where id = ?", sessionId);
                assertMutationBlocked(holder,
                        "update identity.staff_session set id = ? where id = ?", UUID.randomUUID(), sessionId);
                Future<?> logout = pool.submit(() -> sessions.logout(shop.token()));
                waitUntil(() -> !blockedBy(holder).isEmpty(), () -> blockers().toString());
                role.commit();
                assertThat(outcomeOf(checkpoint)).isNull();
                assertThat(outcomeOf(logout)).isNull();
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(jdbc.queryForObject(
                "select id from identity.staff_session where id = ?", UUID.class, sessionId)).isEqualTo(sessionId);
        assertThat(jdbc.queryForObject(
                "select revoked_at is not null from identity.staff_session where id = ?", Boolean.class, sessionId))
                .isTrue();
        assertThatThrownBy(() -> proofs.requireUsable(use(shop, issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    @Timeout(40)
    void contextExpiryDuringRoleWaitDeniesCheckpoint() throws Exception {
        denyAfterExpiryWait("member_context", true);
    }

    @Test
    @Timeout(40)
    void sessionExpiryDuringRoleWaitDeniesCheckpoint() throws Exception {
        denyAfterExpiryWait("staff_session", true);
    }

    @Test
    @Timeout(40)
    void contextExpiryDuringContextLockWaitDeniesCheckpoint() throws Exception {
        denyAfterExpiryWait("member_context", false);
    }

    @Test
    @Timeout(40)
    void sessionExpiryDuringSessionLockWaitDeniesCheckpoint() throws Exception {
        denyAfterExpiryWait("staff_session", false);
    }

    @Test
    @Timeout(40)
    void checkpointSucceedsWhenExpiryRemainsAfterLockWait() throws Exception {
        IssuedContext issued = issuedShop();
        Financial before = nonemptyFinancial();
        Throwable failure = finishWhileBlocked(
                """
                select staff_user_id from organizations.staff_role
                where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                for update
                """,
                new UUID[] {issued.shop().org(), issued.shop().staff()},
                () -> {
                    assertThat(stillCurrent(issued)).isTrue();
                },
                () -> proofs.requireUsable(use(issued.shop(), issued.issued().token())));
        assertThat(failure).isNull();
        proofs.requireUsable(use(issued.shop(), issued.issued().token()));
        assertThat(financial()).isEqualTo(before);
    }

    @Test
    void issuanceAtAnotherLocationReplacesThePreviousContext() {
        Shop shop = shop();
        UUID credential = credential(shop);
        UUID otherLocation = location(shop);
        assign(shop, otherLocation);
        IssuedMemberContext first = proofs.issue(prepare(shop, credential).command(), POLICY);
        OpenedChallenge opened = proofs.openChallenge(new OpenChallenge(
                principal(shop), shop.org(), otherLocation, shop.membership(), credential, MemberContextIssuer.PURPOSE), POLICY);
        IssuedMemberContext second = proofs.issue(command(shop, otherLocation, opened, sign(shop, credential, opened)), POLICY);

        assertThat(revoked(first.contextId())).isTrue();
        assertThat(jdbc.queryForObject(
                "select location_id from identity.member_context where id = ?", UUID.class, second.contextId()))
                .isEqualTo(otherLocation);
        assertThat(liveContexts(shop)).isEqualTo(1);
        proofs.requireUsable(new ContextUse(
                principal(shop), shop.org(), otherLocation, shop.membership(), second.token()));
    }

    @Test
    void separateMembershipsKeepSeparateContextsInOneSession() {
        Shop shop = shop();
        UUID credential = credential(shop);
        UUID otherMembership = membership(shop);
        UUID otherCredential = credential(shop.org(), otherMembership);
        IssuedMemberContext first = proofs.issue(prepare(shop, credential).command(), POLICY);
        OpenedChallenge opened = proofs.openChallenge(new OpenChallenge(
                principal(shop), shop.org(), shop.location(), otherMembership, otherCredential, MemberContextIssuer.PURPOSE), POLICY);
        IssuedMemberContext second = proofs.issue(new IssueContext(
                principal(shop), shop.org(), shop.location(), otherMembership, opened.challengeId(),
                MemberContextIssuer.PURPOSE, opened.nonce(), sign(shop.org(), otherMembership, otherCredential, opened)), POLICY);

        proofs.requireUsable(use(shop, first.token()));
        proofs.requireUsable(new ContextUse(
                principal(shop), shop.org(), shop.location(), otherMembership, second.token()));
        assertThat(liveContexts(shop)).isEqualTo(2);
    }

    private Prepared prepare(Shop shop, UUID credentialId) {
        return prepare(shop, credentialId, POLICY);
    }

    private Prepared prepare(Shop shop, UUID credentialId, SecurityTtlPolicy ttl) {
        OpenedChallenge opened = proofs.openChallenge(new OpenChallenge(
                principal(shop), shop.org(), shop.location(), shop.membership(), credentialId, MemberContextIssuer.PURPOSE), ttl);
        byte[] proof = sign(shop, credentialId, opened);
        return new Prepared(opened, proof, command(shop, opened, proof));
    }

    private byte[] sign(Shop shop, UUID credentialId, OpenedChallenge opened) {
        return sign(shop.org(), shop.membership(), credentialId, opened);
    }

    private byte[] sign(UUID organizationId, UUID membershipId, UUID credentialId, OpenedChallenge opened) {
        return holder.sign(new ProofCheck(
                opened.challengeId(),
                MemberContextIssuer.PURPOSE,
                organizationId,
                membershipId,
                credentialId,
                opened.credentialEpoch(),
                opened.nonce(),
                sha256(opened.nonce()),
                holder.publicKey(),
                "Ed25519",
                new byte[0]));
    }

    private IssueContext command(Shop shop, OpenedChallenge opened, byte[] proof) {
        return command(shop, shop.location(), opened, proof);
    }

    private IssueContext command(Shop shop, UUID locationId, OpenedChallenge opened, byte[] proof) {
        return new IssueContext(
                principal(shop), shop.org(), locationId, shop.membership(), opened.challengeId(),
                MemberContextIssuer.PURPOSE, opened.nonce(), proof);
    }

    private ContextUse use(Shop shop, String token) {
        return new ContextUse(principal(shop), shop.org(), shop.location(), shop.membership(), token);
    }

    private IssuedContext issuedShop() {
        Shop shop = shop();
        UUID credentialId = credential(shop);
        return new IssuedContext(shop, proofs.issue(prepare(shop, credentialId).command(), POLICY), credentialId);
    }

    private void deny(IssuedContext issued) {
        Financial before = nonemptyFinancial();
        assertThatThrownBy(() -> proofs.requireUsable(use(issued.shop(), issued.issued().token())))
                .isInstanceOf(MemberContextDenied.class);
        assertThat(financial()).isEqualTo(before);
    }

    private void commitWhileBlocked(String lockSql, String updateSql, UUID[] keys, Runnable checkpoint)
            throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int pid;
            try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    pid = rows.getInt(1);
                }
            }
            bind(connection, lockSql, keys);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> attempt = pool.submit(checkpoint);
                waitUntil(() -> !blockedBy(pid).isEmpty(), () -> "checkpoint was not blocked: " + blockers());
                bind(connection, updateSql, keys);
                connection.commit();
                assertThat(unwrap(attempt)).isInstanceOf(MemberContextDenied.class);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void denyAfterExpiryWait(String subject, boolean roleLock) throws Exception {
        IssuedContext issued = issuedShop();
        Financial before = nonemptyFinancial();
        String table = "member_context".equals(subject) ? "identity.member_context" : "identity.staff_session";
        UUID id = "member_context".equals(subject) ? issued.issued().contextId() : issued.shop().sessionId();
        jdbc.update("update " + table + " set expires_at = clock_timestamp() + interval '5 seconds' where id = ?", id);
        String lockSql;
        UUID[] keys;
        if (roleLock) {
            lockSql = """
                    select staff_user_id from organizations.staff_role
                    where organization_id = ? and staff_user_id = ? and role = 'BARISTA'
                    for update
                    """;
            keys = new UUID[] {issued.shop().org(), issued.shop().staff()};
        } else if ("member_context".equals(subject)) {
            lockSql = "select id from identity.member_context where id = ? for update";
            keys = new UUID[] {issued.issued().contextId()};
        } else {
            lockSql = "select id from identity.staff_session where id = ? for update";
            keys = new UUID[] {issued.shop().sessionId()};
        }
        Throwable failure = finishWhileBlocked(lockSql, keys, () -> waitUntil(
                () -> !stillCurrent(issued), () -> "database clock did not pass expiry"),
                () -> proofs.requireUsable(use(issued.shop(), issued.issued().token())));
        assertThat(failure).isInstanceOf(MemberContextDenied.class);
        assertThat(financial()).isEqualTo(before);
    }

    private boolean stillCurrent(IssuedContext issued) {
        Boolean sessionLive = jdbc.queryForObject("""
                select expires_at > clock_timestamp() and revoked_at is null
                from identity.staff_session where id = ?
                """, Boolean.class, issued.shop().sessionId());
        Boolean contextLive = jdbc.queryForObject("""
                select expires_at > clock_timestamp() and revoked_at is null
                from identity.member_context where id = ?
                """, Boolean.class, issued.issued().contextId());
        return Boolean.TRUE.equals(sessionLive) && Boolean.TRUE.equals(contextLive);
    }

    private void overlapGrant(Shop shop, Runnable memberPath) throws Exception {
        int grants = jdbc.queryForObject(
                "select count(*) from identity.admin_grant where staff_session_id = ?", Integer.class, shop.sessionId());
        try (Connection grant = dataSource.getConnection()) {
            grant.setAutoCommit(false);
            try (java.sql.Statement timeout = grant.createStatement()) {
                timeout.execute("set lock_timeout = '2s'");
            }
            int grantPid = backendPid(grant);
            long deadlocksBefore = jdbc.queryForObject(
                    "select deadlocks from pg_stat_database where datname = current_database()", Long.class);
            bind(grant, "select id from organizations.organization where id = ? for update", new UUID[] {shop.org()});
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> attempt = pool.submit(memberPath);
                waitUntil(() -> !blockedBy(grantPid).isEmpty(), () -> "member path was not blocked: " + blockers());
                int memberPid = waiterPid(grantPid);
                insertGrant(grant, shop.sessionId(), shop.org());
                assertKeyShareCompatible(memberPid, shop.sessionId());
                assertThat(jdbc.queryForObject(
                        "select cardinality(pg_blocking_pids(?))", Integer.class, grantPid)).isZero();
                if (blockedBy(grantPid).isEmpty()) {
                    long deadlocks = jdbc.queryForObject(
                            "select deadlocks from pg_stat_database where datname = current_database()", Long.class);
                    throw new AssertionError("grant insert removed the waiting member path: deadlocks "
                            + deadlocksBefore + "->" + deadlocks + " cause=" + failureText(outcomeOf(attempt)));
                }
                grant.commit();
                assertThat(outcomeOf(attempt)).isNull();
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from identity.admin_grant where staff_session_id = ?", Integer.class, shop.sessionId()))
                .isEqualTo(grants + 1);
    }

    private static void insertGrant(Connection grant, UUID sessionId, UUID organizationId) throws SQLException {
        byte[] digest = new byte[32];
        ThreadLocalRandom.current().nextBytes(digest);
        try (PreparedStatement statement = grant.prepareStatement("""
                insert into identity.admin_grant
                    (staff_session_id, token_sha256, scope_type, organization_id, created_at, expires_at)
                select ?, ?, 'ORGANIZATION', ?, created, created + interval '5 minutes'
                from (select clock_timestamp() as created) clock
                """)) {
            statement.setObject(1, sessionId);
            statement.setBytes(2, digest);
            statement.setObject(3, organizationId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("admin grant was not inserted", "02000");
            }
        } catch (SQLException failure) {
            throw new SQLException("admin grant sqlstate=" + failure.getSQLState(), failure.getSQLState(), failure);
        }
    }

    private void assertMutationBlocked(int holderPid, String sql, UUID... keys) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int pid = backendPid(connection);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> attempt = pool.submit(() -> {
                    try (PreparedStatement statement = connection.prepareStatement(sql)) {
                        for (int index = 0; index < keys.length; index++) {
                            statement.setObject(index + 1, keys[index]);
                        }
                        statement.executeUpdate();
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure.getSQLState(), failure);
                    }
                });
                waitUntil(() -> blockedBy(holderPid).stream().anyMatch(row -> row.startsWith(pid + " ")),
                        () -> "mutation was not blocked: " + blockers());
                assertThat(jdbc.queryForObject("select pg_cancel_backend(?)", Boolean.class, pid)).isTrue();
                Throwable failure = outcomeOf(attempt);
                assertThat(failure).isInstanceOf(IllegalStateException.class);
                assertThat(failure.getMessage()).isEqualTo("57014");
                connection.rollback();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private Throwable finishWhileBlocked(String lockSql, UUID[] keys, Runnable whileBlocked, Runnable checkpoint)
            throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int pid = backendPid(connection);
            bind(connection, lockSql, keys);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> attempt = pool.submit(checkpoint);
                waitUntil(() -> !blockedBy(pid).isEmpty(), () -> "checkpoint was not blocked: " + blockers());
                whileBlocked.run();
                connection.commit();
                return outcomeOf(attempt);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void assertKeyShareCompatible(int holderPid, UUID sessionId) throws Exception {
        try (Connection probe = dataSource.getConnection()) {
            probe.setAutoCommit(false);
            try (java.sql.Statement timeout = probe.createStatement()) {
                timeout.execute("set lock_timeout = '2s'");
            }
            int probePid = backendPid(probe);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> attempt = pool.submit(() -> {
                    try (PreparedStatement statement = probe.prepareStatement(
                            "select id from identity.staff_session where id = ? for key share")) {
                        statement.setObject(1, sessionId);
                        try (ResultSet rows = statement.executeQuery()) {
                            if (!rows.next()) {
                                throw new IllegalStateException("session missing");
                            }
                        }
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure.getSQLState(), failure);
                    }
                });
                waitUntil(() -> attempt.isDone()
                                || blockedBy(holderPid).stream().anyMatch(row -> row.startsWith(probePid + " ")),
                        () -> "key share did not finish: " + blockers());
                if (blockedBy(holderPid).stream().anyMatch(row -> row.startsWith(probePid + " "))) {
                    jdbc.queryForObject("select pg_cancel_backend(?)", Boolean.class, probePid);
                    outcomeOf(attempt);
                    throw new AssertionError("FOR KEY SHARE waited behind session lock " + holderPid
                            + " locks=" + tupleModes(holderPid, "staff_session"));
                }
                Throwable failure = outcomeOf(attempt);
                if (failure != null) {
                    throw new AssertionError("FOR KEY SHARE failed: " + failure.getMessage(), failure);
                }
                probe.rollback();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private List<String> tupleModes(int pid, String table) {
        return jdbc.queryForList("""
                select l.locktype || ':' || coalesce(n.nspname || '.' || c.relname, '?')
                    || ':' || l.mode || ':' || l.granted
                from pg_locks l
                left join pg_class c on c.oid = l.relation
                left join pg_namespace n on n.oid = c.relnamespace
                where l.pid = ? and (? = '' or c.relname = ?)
                """, String.class, pid, table, table);
    }

    private int waiterPid(int blockerPid) {
        return jdbc.queryForObject("""
                select pid from pg_stat_activity
                where ? = any(pg_blocking_pids(pid))
                order by pid
                limit 1
                """, Integer.class, blockerPid);
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static String failureText(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            text.append(current.getClass().getSimpleName());
            if (current instanceof SQLException sql) {
                text.append(" sqlstate=").append(sql.getSQLState());
            }
            if (current.getMessage() != null) {
                text.append(' ').append(current.getMessage());
            }
            text.append(" | ");
        }
        return text.toString();
    }

    private static Throwable outcomeOf(Future<?> future) throws Exception {
        try {
            future.get(20, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
    }

    private static void bind(Connection connection, String sql, UUID[] keys) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < keys.length; index++) {
                statement.setObject(index + 1, keys[index]);
            }
            if (sql.stripLeading().regionMatches(true, 0, "select", 0, 6)) {
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("lock target missing");
                    }
                }
            } else if (statement.executeUpdate() < 1) {
                throw new IllegalStateException("revocation missed");
            }
        }
    }

    private static StaffPrincipal principal(Shop shop) {
        return new StaffPrincipal(shop.staff(), shop.sessionId());
    }

    private Shop shop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?) returning id
                """, UUID.class, "b" + suffix, PASSWORD_HASH);
        UUID org = jdbc.queryForObject("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values ('7707083893', 'Legal', 'Display', 'Contact', ?, 'Europe/Moscow', ?)
                returning id
                """, UUID.class, suffix + "@b.test", staff);
        jdbc.update("""
                update organizations.organization
                set approval_status = 'APPROVED', approved_by = ?, approved_at = clock_timestamp(),
                    updated_at = clock_timestamp(), version = version + 1
                where id = ?
                """, staff, org);
        UUID location = location(org);
        UUID customer = customer();
        UUID membership = membership(org, customer);
        jdbc.update("""
                insert into organizations.staff_role (organization_id, staff_user_id, role, status)
                values (?, ?, 'BARISTA', 'ACTIVE')
                """, org, staff);
        LiveSession session = session(staff);
        assign(org, staff, location);
        return new Shop(org, staff, membership, location, session.sessionId(), session.token());
    }

    private UUID location(Shop shop) {
        return location(shop.org());
    }

    private UUID location(UUID organizationId) {
        return jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text, lifecycle_status)
                values (?, 'Shop', 'Street 1', 'ACTIVE') returning id
                """, UUID.class, organizationId);
    }

    private void assign(Shop shop, UUID locationId) {
        assign(shop.org(), shop.staff(), locationId);
    }

    private void assign(UUID organizationId, UUID staffId, UUID locationId) {
        jdbc.update("""
                insert into organizations.location_assignment
                    (organization_id, staff_user_id, location_id, role, status)
                values (?, ?, ?, 'BARISTA', 'ACTIVE')
                """, organizationId, staffId, locationId);
    }

    private UUID customer() {
        byte[] hmac = new byte[32];
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(hmac);
        ThreadLocalRandom.current().nextBytes(cipher);
        return jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE') returning id
                """, UUID.class, hmac, cipher);
    }

    private UUID membership(Shop shop) {
        return membership(shop.org(), customer());
    }

    private UUID membership(UUID organizationId, UUID customerId) {
        return jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE') returning id
                """, UUID.class, organizationId, customerId);
    }

    private UUID credential(Shop shop) {
        return credential(shop.org(), shop.membership());
    }

    private UUID credential(UUID organizationId, UUID membershipId) {
        UUID credentialId = UUID.randomUUID();
        jdbc.update("""
                insert into identity.membership_credential (
                    credential_id, organization_id, membership_id, key_algorithm, verification_key, epoch, status)
                values (?, ?, ?, 'Ed25519', ?, 1, 'ACTIVE')
                """, credentialId, organizationId, membershipId, holder.publicKey());
        return credentialId;
    }

    private LiveSession session(Shop shop) {
        return new LiveSession(shop.sessionId(), shop.token());
    }

    private LiveSession session(UUID staffId) {
        String token = OpaqueTokens.generate();
        UUID sessionId = jdbc.queryForObject("""
                insert into identity.staff_session (staff_user_id, token_sha256, created_at, expires_at)
                values (?, ?, clock_timestamp(), clock_timestamp() + interval '8 hours')
                returning id
                """, UUID.class, staffId, OpaqueTokens.sha256(token).orElseThrow());
        return new LiveSession(sessionId, token);
    }

    private void insertContext(
            UUID organizationId, UUID locationId, UUID membershipId, UUID staffId, UUID sessionId,
            UUID credentialId, byte[] tokenHash) {
        jdbc.update("""
                insert into identity.member_context (
                    id, token_sha256, organization_id, location_id, membership_id, staff_user_id,
                    staff_session_id, credential_id, credential_epoch, issued_at, expires_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, 1, clock_timestamp(), clock_timestamp() + interval '1 minute')
                """, UUID.randomUUID(), tokenHash, organizationId, locationId, membershipId, staffId,
                sessionId, credentialId);
    }

    private boolean consumed(UUID challengeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select consumed_at is not null from identity.credential_challenge where challenge_id = ?",
                Boolean.class, challengeId));
    }

    private boolean revoked(UUID contextId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select revoked_at is not null from identity.member_context where id = ?",
                Boolean.class, contextId));
    }

    private int liveContexts(Shop shop) {
        return jdbc.queryForObject("""
                select count(*) from identity.member_context
                where staff_session_id = ? and revoked_at is null
                """, Integer.class, shop.sessionId());
    }

    private int contextCount(Shop shop) {
        return jdbc.queryForObject(
                "select count(*) from identity.member_context where staff_session_id = ?",
                Integer.class, shop.sessionId());
    }

    private byte[] storedHash(UUID contextId) {
        return jdbc.queryForObject(
                "select token_sha256 from identity.member_context where id = ?", byte[].class, contextId);
    }

    private List<String> textColumns() {
        return jdbc.queryForList("""
                select column_name from information_schema.columns
                where table_schema = 'identity'
                  and table_name in ('membership_credential', 'credential_challenge', 'member_context')
                  and data_type in ('text', 'character varying')
                """, String.class);
    }

    private Financial nonemptyFinancial() {
        if ("[]".equals(projection("loyalty.ledger_entry"))) {
            Shop points = shop();
            Shop stamps = shop();
            program(points.org(), "POINTS",
                    "{\"rulesSchemaVersion\":1,\"cashbackPercent\":5,\"maxRedemptionPercent\":50,\"pointsLifetimeDays\":180}");
            program(stamps.org(), "STAMPS", "{\"rulesSchemaVersion\":1,\"threshold\":1}");
            loyalty.recordPointsPurchase(new PointsPurchaseCommand(
                    points.org(), points.location(), points.membership(), points.staff(),
                    "b2-points-" + points.org(), 100_000, 0));
            loyalty.recordStampPurchase(new StampPurchaseCommand(
                    stamps.org(), stamps.location(), stamps.membership(), stamps.staff(),
                    "b2-stamps-" + stamps.org(), 5_000, 1));
        }
        Financial snapshot = financial();
        assertThat(snapshot.accounts()).isNotEqualTo("[]");
        assertThat(snapshot.lots()).isNotEqualTo("[]");
        assertThat(snapshot.cycles()).isNotEqualTo("[]");
        assertThat(snapshot.rewards()).isNotEqualTo("[]");
        assertThat(snapshot.ledger()).isNotEqualTo("[]");
        assertThat(snapshot.operations()).isNotEqualTo("[]");
        assertThat(snapshot.outbox()).isNotEqualTo("[]");
        return snapshot;
    }

    private Financial financial() {
        return new Financial(
                projection("loyalty.account"),
                projection("loyalty.points_lot"),
                projection("loyalty.stamp_cycle"),
                projection("loyalty.reward"),
                projection("loyalty.ledger_entry"),
                projection("loyalty.operation"),
                projection("infrastructure.outbox_event"));
    }

    private String projection(String table) {
        return jdbc.queryForObject("""
                select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]'::jsonb)::text
                from %s t
                """.formatted(table), String.class);
    }

    private void program(UUID organizationId, String type, String rules) {
        jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 1, ?, cast(? as jsonb))
                """, organizationId, type, rules);
    }

    private List<String> blockers() {
        return jdbc.queryForList("""
                select pid::text || ' blocked-by ' || pg_blocking_pids(pid)::text
                from pg_stat_activity
                where pid <> pg_backend_pid() and cardinality(pg_blocking_pids(pid)) > 0
                """, String.class);
    }

    private List<String> blockedBy(int pid) {
        String token = "\\b" + pid + "\\b";
        List<String> matched = new ArrayList<>();
        for (String row : blockers()) {
            int marker = row.indexOf("blocked-by");
            if (marker >= 0 && row.substring(marker).matches(".*" + token + ".*")) {
                matched.add(row);
            }
        }
        return matched;
    }

    private void waitUntil(BooleanSupplier condition, java.util.function.Supplier<String> detail) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }
        throw new AssertionError(detail.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch expired");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }

    private static List<Object> settle(Future<IssuedMemberContext> left, Future<IssuedMemberContext> right)
            throws Exception {
        List<Object> results = new ArrayList<>();
        results.add(outcome(left));
        results.add(outcome(right));
        return results;
    }

    private static Object outcome(Future<IssuedMemberContext> future) throws Exception {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof MemberContextDenied denied) {
                return denied;
            }
            throw failure;
        }
    }

    private static Throwable unwrap(Future<?> future) throws Exception {
        try {
            future.get(20, TimeUnit.SECONDS);
            return new IllegalStateException("expected denial");
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String sha256(Path path) throws Exception {
        return java.util.HexFormat.of().formatHex(sha256(Files.readAllBytes(path)));
    }

    private record IssuedContext(Shop shop, IssuedMemberContext issued, UUID credentialId) {
    }

    private record Shop(UUID org, UUID staff, UUID membership, UUID location, UUID sessionId, String token) {
    }

    private record LiveSession(UUID sessionId, String token) {
    }

    private record Prepared(OpenedChallenge opened, byte[] proof, IssueContext command) {
    }

    private record Financial(
            String accounts,
            String lots,
            String cycles,
            String rewards,
            String ledger,
            String operations,
            String outbox) {
    }

    private final class RowLock implements AutoCloseable {
        private final Connection connection;
        private final int pid;
        private boolean open = true;

        private RowLock(UUID sessionId) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    pid = rows.getInt(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "select id from identity.staff_session where id = ? for update")) {
                statement.setObject(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("session is missing");
                    }
                }
            }
        }

        private int pid() {
            return pid;
        }

        private void release() throws SQLException {
            if (open) {
                connection.commit();
                open = false;
            }
        }

        @Override
        public void close() throws SQLException {
            if (open) {
                connection.rollback();
                open = false;
            }
            connection.close();
        }
    }
}
