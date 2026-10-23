package dev.loyalty.platform.loyalty.stamps;

import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.tx.CallerTransaction;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Read-only same-mode history check for a new REWARD_ONLY command.
 * Matches the published-history rule used by {@code JdbcSameModeProgramResolver}
 * without parsing thresholds or inventing a missing-program policy.
 */
final class SameModeHistoryGuard {

    private SameModeHistoryGuard() {
    }

    static void rejectMixedHistory(JdbcClient jdbc, UUID organizationId) {
        CallerTransaction.requireWrite();
        List<Version> locked = jdbc.sql("""
                select id, version_number, program_type
                from loyalty.program_version
                where organization_id = :organizationId
                order by id
                for share
                """)
                .param("organizationId", organizationId)
                .query((rs, row) -> new Version(
                        rs.getObject("id", UUID.class),
                        rs.getInt("version_number"),
                        rs.getString("program_type")))
                .list();
        if (locked.isEmpty()) {
            return;
        }
        Version latest = locked.get(0);
        for (Version version : locked) {
            if (version.versionNumber() > latest.versionNumber()
                    || (version.versionNumber() == latest.versionNumber()
                            && version.id().compareTo(latest.id()) > 0)) {
                latest = version;
            }
        }
        for (Version version : locked) {
            if (!latest.programType().equals(version.programType())) {
                throw new LoyaltyFailure(LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
            }
        }
    }

    private record Version(UUID id, int versionNumber, String programType) {
    }
}
