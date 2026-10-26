package dev.loyalty.platform.identity.membercontext;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.identity.domain.OpaqueTokens;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.ContextUse;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.IssueContext;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.IssuedMemberContext;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.OpenChallenge;
import dev.loyalty.platform.identity.membercontext.MemberContextCommands.OpenedChallenge;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class MemberContextIssuer {

    static final String PURPOSE = "PRESENT_MEMBERSHIP";

    private final JdbcClient jdbc;
    private final HolderProofVerifier verifier;
    private final TransactionTemplate transaction;
    private final SecureRandom random = new SecureRandom();

    public MemberContextIssuer(
            JdbcClient jdbc, PlatformTransactionManager transactions, HolderProofVerifier verifier) {
        this.jdbc = jdbc;
        this.verifier = verifier;
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setReadOnly(false);
        this.transaction = template;
    }

    public OpenedChallenge openChallenge(OpenChallenge command, SecurityTtlPolicy ttl) {
        requireOwnTransaction();
        requirePolicy(ttl);
        try {
            return transaction.execute(status -> openLocked(command, ttl));
        } catch (MemberContextDenied denied) {
            throw denied;
        } catch (DataIntegrityViolationException failure) {
            throw new MemberContextDenied();
        }
    }

    public IssuedMemberContext issue(IssueContext command, SecurityTtlPolicy ttl) {
        return issue(command, ttl, () -> { }, () -> { });
    }

    IssuedMemberContext issue(IssueContext command, SecurityTtlPolicy ttl, Runnable afterClaim) {
        return issue(command, ttl, afterClaim, () -> { });
    }

    IssuedMemberContext issue(
            IssueContext command, SecurityTtlPolicy ttl, Runnable afterClaim, Runnable afterRevoke) {
        requireOwnTransaction();
        requirePolicy(ttl);
        if (afterClaim == null || afterRevoke == null) {
            throw new MemberContextDenied();
        }
        try {
            IssuedMemberContext issued = transaction.execute(status ->
                    issueLocked(command, ttl, afterClaim, afterRevoke));
            if (issued == null) {
                throw new MemberContextDenied();
            }
            return issued;
        } catch (MemberContextDenied denied) {
            throw denied;
        } catch (RuntimeException failure) {
            if (failure instanceof MemberContextDenied denied) {
                throw denied;
            }
            throw new MemberContextDenied();
        }
    }

    /**
     * Authoritative checkpoint for one short transaction. Re-reads the live session, the context row,
     * staff, BARISTA role, location assignment, organization, location, membership, customer, and credential.
     * After the last row lock, expiry is read again with {@code clock_timestamp()}.
     * A logout or revoke that commits after this method returns is outside the check (Policy A).
     * This method does not call a loyalty command.
     */
    public void requireUsable(ContextUse use) {
        requireOwnTransaction();
        try {
            transaction.executeWithoutResult(status -> checkpointLocked(use));
        } catch (MemberContextDenied denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new MemberContextDenied();
        }
    }

    public long rotate(UUID credentialId) {
        requireOwnTransaction();
        try {
            Long epoch = transaction.execute(status -> rotateLocked(credentialId));
            if (epoch == null) {
                throw new MemberContextDenied();
            }
            return epoch;
        } catch (MemberContextDenied denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new MemberContextDenied();
        }
    }

    private static void requireOwnTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new MemberContextDenied();
        }
    }

    private OpenedChallenge openLocked(OpenChallenge command, SecurityTtlPolicy ttl) {
        if (command == null || command.principal() == null || !PURPOSE.equals(command.purpose())) {
            throw new MemberContextDenied();
        }
        LockedSession session = lockLiveSession(command.principal());
        requireEligible(command.organizationId(), command.locationId(), command.membershipId(), session.staffUserId());
        CredentialRow credential = lockCredential(command.credentialId());
        if (!command.organizationId().equals(credential.organizationId())
                || !command.membershipId().equals(credential.membershipId())
                || !credential.active()) {
            throw new MemberContextDenied();
        }
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        UUID challengeId = UUID.randomUUID();
        OffsetDateTime expiresAt = jdbc.sql("""
                insert into identity.credential_challenge (
                    challenge_id, nonce_sha256, organization_id, membership_id, credential_id,
                    credential_epoch, purpose, issued_at, expires_at)
                values (
                    :challengeId, :nonceHash, :organizationId, :membershipId, :credentialId,
                    :epoch, :purpose, clock_timestamp(),
                    clock_timestamp() + (cast(:lifetimeSeconds as numeric) * interval '1 second'))
                returning expires_at
                """)
                .param("challengeId", challengeId)
                .param("nonceHash", sha256(nonce))
                .param("organizationId", credential.organizationId())
                .param("membershipId", credential.membershipId())
                .param("credentialId", credential.credentialId())
                .param("epoch", credential.epoch())
                .param("purpose", PURPOSE)
                .param("lifetimeSeconds", ttl.challengeSeconds())
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class))
                .single();
        return new OpenedChallenge(challengeId, nonce, expiresAt.toInstant(), credential.epoch());
    }

    private IssuedMemberContext issueLocked(
            IssueContext command, SecurityTtlPolicy ttl, Runnable afterClaim, Runnable afterRevoke) {
        if (command == null || command.principal() == null || command.nonce() == null || command.proof() == null) {
            throw new MemberContextDenied();
        }
        ChallengeRow challenge = loadChallenge(command.challengeId()).orElseThrow(MemberContextDenied::new);
        if (!PURPOSE.equals(command.purpose()) || !command.purpose().equals(challenge.purpose())
                || !command.organizationId().equals(challenge.organizationId())
                || !command.membershipId().equals(challenge.membershipId())) {
            throw new MemberContextDenied();
        }
        byte[] nonceHash = sha256(command.nonce());
        if (!MessageDigest.isEqual(nonceHash, challenge.nonceSha256())) {
            throw new MemberContextDenied();
        }
        CredentialRow preview = loadCredential(challenge.credentialId()).orElseThrow(MemberContextDenied::new);
        boolean verified;
        try {
            verified = verifier.verifies(new ProofCheck(
                    challenge.challengeId(),
                    challenge.purpose(),
                    challenge.organizationId(),
                    challenge.membershipId(),
                    challenge.credentialId(),
                    challenge.credentialEpoch(),
                    command.nonce(),
                    challenge.nonceSha256(),
                    preview.verificationKey(),
                    preview.keyAlgorithm(),
                    command.proof()));
        } catch (RuntimeException failure) {
            verified = false;
        }
        if (!verified) {
            throw new MemberContextDenied();
        }

        LockedSession session = lockLiveSession(command.principal());
        requireEligible(command.organizationId(), command.locationId(), command.membershipId(), session.staffUserId());
        CredentialRow credential = lockCredential(challenge.credentialId());
        if (!credential.active()
                || credential.epoch() != challenge.credentialEpoch()
                || !credential.organizationId().equals(challenge.organizationId())
                || !credential.membershipId().equals(challenge.membershipId())
                || !MessageDigest.isEqual(credential.verificationKey(), preview.verificationKey())) {
            throw new MemberContextDenied();
        }
        UUID claimed = claim(challenge, nonceHash);
        afterClaim.run();
        revokeLiveContexts(session.sessionId(), challenge.membershipId());
        afterRevoke.run();
        return insertContext(command, session, credential, ttl);
    }

    private UUID claim(ChallengeRow challenge, byte[] nonceHash) {
        Optional<UUID> claimed = jdbc.sql("""
                update identity.credential_challenge
                set consumed_at = clock_timestamp()
                where challenge_id = :challengeId
                  and nonce_sha256 = :nonceHash
                  and purpose = :purpose
                  and organization_id = :organizationId
                  and membership_id = :membershipId
                  and credential_id = :credentialId
                  and credential_epoch = :epoch
                  and consumed_at is null
                  and expires_at > clock_timestamp()
                returning challenge_id
                """)
                .param("challengeId", challenge.challengeId())
                .param("nonceHash", nonceHash)
                .param("purpose", challenge.purpose())
                .param("organizationId", challenge.organizationId())
                .param("membershipId", challenge.membershipId())
                .param("credentialId", challenge.credentialId())
                .param("epoch", challenge.credentialEpoch())
                .query(UUID.class)
                .optional();
        return claimed.orElseThrow(MemberContextDenied::new);
    }

    private void checkpointLocked(ContextUse use) {
        if (use == null || use.principal() == null || use.token() == null) {
            throw new MemberContextDenied();
        }
        byte[] digest = OpaqueTokens.sha256(use.token()).orElseThrow(MemberContextDenied::new);
        LockedSession session = lockLiveSession(use.principal());
        ContextRow context = jdbc.sql("""
                select id, organization_id, location_id, membership_id, staff_user_id, staff_session_id,
                       credential_id, credential_epoch
                from identity.member_context
                where token_sha256 = :digest
                  and revoked_at is null
                  and expires_at > clock_timestamp()
                for share
                """)
                .param("digest", digest)
                .query((rs, row) -> new ContextRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("location_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("staff_user_id", UUID.class),
                        rs.getObject("staff_session_id", UUID.class),
                        rs.getObject("credential_id", UUID.class),
                        rs.getLong("credential_epoch")))
                .optional()
                .orElseThrow(MemberContextDenied::new);
        if (!context.organizationId().equals(use.organizationId())
                || !context.locationId().equals(use.locationId())
                || !context.membershipId().equals(use.membershipId())
                || !context.staffSessionId().equals(session.sessionId())
                || !context.staffUserId().equals(session.staffUserId())) {
            throw new MemberContextDenied();
        }
        requireEligible(
                context.organizationId(), context.locationId(), context.membershipId(), session.staffUserId());
        CredentialRow credential = lockCredential(context.credentialId());
        if (!credential.active() || credential.epoch() != context.credentialEpoch()
                || !credential.organizationId().equals(context.organizationId())
                || !credential.membershipId().equals(context.membershipId())) {
            throw new MemberContextDenied();
        }
        requireCurrentExpiry(session.sessionId(), context.id());
    }

    private long rotateLocked(UUID credentialId) {
        CredentialRow current = lockCredential(credentialId);
        if (!current.active()) {
            throw new MemberContextDenied();
        }
        jdbc.sql("""
                update identity.membership_credential
                set epoch = epoch + 1, updated_at = clock_timestamp()
                where credential_id = :id and status = 'ACTIVE'
                """)
                .param("id", credentialId)
                .update();
        return current.epoch() + 1;
    }

    private LockedSession lockLiveSession(StaffPrincipal principal) {
        if (principal.sessionId() == null || principal.staffUserId() == null) {
            throw new MemberContextDenied();
        }
        LockedSession session = jdbc.sql("""
                select id, staff_user_id
                from identity.staff_session
                where id = :id
                  and revoked_at is null
                  and expires_at > clock_timestamp()
                for no key update
                """)
                .param("id", principal.sessionId())
                .query((rs, row) -> new LockedSession(
                        rs.getObject("id", UUID.class),
                        rs.getObject("staff_user_id", UUID.class)))
                .optional()
                .orElseThrow(MemberContextDenied::new);
        if (!session.staffUserId().equals(principal.staffUserId())) {
            throw new MemberContextDenied();
        }
        return session;
    }

    private void requireCurrentExpiry(UUID sessionId, UUID contextId) {
        Boolean current = jdbc.sql("""
                select s.expires_at > clock_timestamp()
                   and c.expires_at > clock_timestamp()
                from identity.staff_session s
                cross join identity.member_context c
                where s.id = :sessionId
                  and c.id = :contextId
                  and s.revoked_at is null
                  and c.revoked_at is null
                """)
                .param("sessionId", sessionId)
                .param("contextId", contextId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (!current) {
            throw new MemberContextDenied();
        }
    }

    private void requireEligible(UUID organizationId, UUID locationId, UUID membershipId, UUID staffUserId) {
        if (organizationId == null || locationId == null || membershipId == null || staffUserId == null) {
            throw new MemberContextDenied();
        }
        if (share("""
                select id from organizations.organization
                where id = :organizationId and approval_status = 'APPROVED'
                for share
                """, organizationId, null, null, null).isEmpty()) {
            throw new MemberContextDenied();
        }
        if (share("""
                select id from organizations.location
                where organization_id = :organizationId and id = :locationId and lifecycle_status = 'ACTIVE'
                for share
                """, organizationId, locationId, null, null).isEmpty()) {
            throw new MemberContextDenied();
        }
        UUID customerId = share("""
                select customer_id from customers.membership
                where organization_id = :organizationId and id = :membershipId and state = 'ACTIVE'
                for share
                """, organizationId, null, membershipId, null).orElseThrow(MemberContextDenied::new);
        if (share("""
                select id from customers.customer
                where id = :customerId and status = 'ACTIVE'
                for share
                """, null, null, null, customerId).isEmpty()) {
            throw new MemberContextDenied();
        }
        if (share("""
                select id from identity.staff_user
                where id = :staffUserId and status = 'ACTIVE'
                for share
                """, null, null, staffUserId, null).isEmpty()) {
            throw new MemberContextDenied();
        }
        if (share("""
                select staff_user_id from organizations.staff_role
                where organization_id = :organizationId and staff_user_id = :staffUserId
                  and role = 'BARISTA' and status = 'ACTIVE'
                for share
                """, organizationId, null, staffUserId, null).isEmpty()) {
            throw new MemberContextDenied();
        }
        if (share("""
                select staff_user_id from organizations.location_assignment
                where organization_id = :organizationId and staff_user_id = :staffUserId
                  and location_id = :locationId and role = 'BARISTA' and status = 'ACTIVE'
                for share
                """, organizationId, locationId, staffUserId, null).isEmpty()) {
            throw new MemberContextDenied();
        }
    }

    private Optional<UUID> share(
            String sql, UUID organizationId, UUID locationId, UUID staffOrMembershipId, UUID customerId) {
        var query = jdbc.sql(sql);
        if (organizationId != null) {
            query = query.param("organizationId", organizationId);
        }
        if (locationId != null) {
            query = query.param("locationId", locationId);
        }
        if (staffOrMembershipId != null) {
            query = query.param("membershipId", staffOrMembershipId).param("staffUserId", staffOrMembershipId);
        }
        if (customerId != null) {
            query = query.param("customerId", customerId);
        }
        return query.query(UUID.class).optional();
    }

    private CredentialRow lockCredential(UUID credentialId) {
        return jdbc.sql("""
                select credential_id, organization_id, membership_id, key_algorithm, verification_key,
                       epoch, status, revoked_at
                from identity.membership_credential
                where credential_id = :id
                for update
                """)
                .param("id", credentialId)
                .query((rs, row) -> credential(rs))
                .optional()
                .orElseThrow(MemberContextDenied::new);
    }

    private Optional<CredentialRow> loadCredential(UUID credentialId) {
        return jdbc.sql("""
                select credential_id, organization_id, membership_id, key_algorithm, verification_key,
                       epoch, status, revoked_at
                from identity.membership_credential
                where credential_id = :id
                """)
                .param("id", credentialId)
                .query((rs, row) -> credential(rs))
                .optional();
    }

    private static CredentialRow credential(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new CredentialRow(
                rs.getObject("credential_id", UUID.class),
                rs.getObject("organization_id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getString("key_algorithm"),
                rs.getBytes("verification_key"),
                rs.getLong("epoch"),
                rs.getString("status"),
                "ACTIVE".equals(rs.getString("status")) && rs.getObject("revoked_at", OffsetDateTime.class) == null);
    }

    private Optional<ChallengeRow> loadChallenge(UUID challengeId) {
        return jdbc.sql("""
                select challenge_id, nonce_sha256, purpose, organization_id, membership_id,
                       credential_id, credential_epoch
                from identity.credential_challenge
                where challenge_id = :id
                """)
                .param("id", challengeId)
                .query((rs, row) -> new ChallengeRow(
                        rs.getObject("challenge_id", UUID.class),
                        rs.getBytes("nonce_sha256"),
                        rs.getString("purpose"),
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("credential_id", UUID.class),
                        rs.getLong("credential_epoch")))
                .optional();
    }

    private void revokeLiveContexts(UUID sessionId, UUID membershipId) {
        jdbc.sql("""
                update identity.member_context
                set revoked_at = clock_timestamp()
                where staff_session_id = :sessionId
                  and membership_id = :membershipId
                  and revoked_at is null
                """)
                .param("sessionId", sessionId)
                .param("membershipId", membershipId)
                .update();
    }

    private IssuedMemberContext insertContext(
            IssueContext command, LockedSession session, CredentialRow credential, SecurityTtlPolicy ttl) {
        String token = OpaqueTokens.generate();
        byte[] digest = OpaqueTokens.sha256(token).orElseThrow(MemberContextDenied::new);
        UUID contextId = UUID.randomUUID();
        OffsetDateTime expiresAt = jdbc.sql("""
                insert into identity.member_context (
                    id, token_sha256, organization_id, location_id, membership_id, staff_user_id,
                    staff_session_id, credential_id, credential_epoch, issued_at, expires_at)
                values (
                    :id, :digest, :organizationId, :locationId, :membershipId, :staffUserId,
                    :sessionId, :credentialId, :epoch, clock_timestamp(),
                    clock_timestamp() + (cast(:lifetimeSeconds as numeric) * interval '1 second'))
                returning expires_at
                """)
                .param("id", contextId)
                .param("digest", digest)
                .param("organizationId", command.organizationId())
                .param("locationId", command.locationId())
                .param("membershipId", command.membershipId())
                .param("staffUserId", session.staffUserId())
                .param("sessionId", session.sessionId())
                .param("credentialId", credential.credentialId())
                .param("epoch", credential.epoch())
                .param("lifetimeSeconds", ttl.contextSeconds())
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class))
                .single();
        return new IssuedMemberContext(contextId, token, expiresAt.toInstant(), credential.epoch());
    }

    private static void requirePolicy(SecurityTtlPolicy ttl) {
        if (ttl == null) {
            throw new MemberContextDenied();
        }
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    private record LockedSession(UUID sessionId, UUID staffUserId) {
    }

    private record CredentialRow(
            UUID credentialId,
            UUID organizationId,
            UUID membershipId,
            String keyAlgorithm,
            byte[] verificationKey,
            long epoch,
            String status,
            boolean active) {
    }

    private record ChallengeRow(
            UUID challengeId,
            byte[] nonceSha256,
            String purpose,
            UUID organizationId,
            UUID membershipId,
            UUID credentialId,
            long credentialEpoch) {
    }

    private record ContextRow(
            UUID id,
            UUID organizationId,
            UUID locationId,
            UUID membershipId,
            UUID staffUserId,
            UUID staffSessionId,
            UUID credentialId,
            long credentialEpoch) {
    }
}
