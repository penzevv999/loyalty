package dev.loyalty.platform.loyalty.program;

import java.util.List;
import java.util.UUID;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.rules.ProgramRulesParser;
import dev.loyalty.platform.loyalty.tx.CallerTransaction;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcSameModeProgramResolver implements SameModeProgramResolver {

    private final JdbcClient jdbc;
    private final ProgramRulesParser rules;

    public JdbcSameModeProgramResolver(JdbcClient jdbc, ProgramRulesParser rules) {
        this.jdbc = jdbc;
        this.rules = rules;
    }

    @Override
    public ResolvedProgram resolve(UUID organizationId) {
        CallerTransaction.requireWrite();
        if (organizationId == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED);
        }
        List<VersionRow> locked = jdbc.sql("""
                select id, version_number, program_type, rules::text as rules_json
                from loyalty.program_version
                where organization_id = :organizationId
                order by id
                for share
                """)
                .param("organizationId", organizationId)
                .query((rs, row) -> new VersionRow(
                        rs.getObject("id", UUID.class),
                        rs.getInt("version_number"),
                        rs.getString("program_type"),
                        rs.getString("rules_json")))
                .list();
        if (locked.isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED);
        }
        String programType = locked.get(0).programType();
        for (VersionRow version : locked) {
            if (!programType.equals(version.programType())) {
                throw new LoyaltyFailure(LoyaltyErrorCode.PROGRAM_SWITCH_UNSUPPORTED);
            }
        }
        UUID latest = jdbc.sql("""
                select id
                from loyalty.program_version
                where organization_id = :organizationId
                order by version_number desc, id desc
                limit 1
                """)
                .param("organizationId", organizationId)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
        VersionRow selected = locked.stream()
                .filter(version -> version.id().equals(latest))
                .findFirst()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.PROGRAM_NOT_CONFIGURED));
        for (VersionRow version : locked) {
            rules.parse(version.programType(), version.rulesJson());
        }
        return new ResolvedProgram(
                selected.id(),
                selected.versionNumber(),
                selected.programType(),
                rules.parse(selected.programType(), selected.rulesJson()));
    }

    private record VersionRow(UUID id, int versionNumber, String programType, String rulesJson) {
    }
}
