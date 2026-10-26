package dev.loyalty.platform.webcard;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads stored loyalty projections for one server-chosen membership.
 * Balance comes from {@code loyalty.account.balance}, stamp progress from the open cycle.
 * This reader does not sum the ledger and does not call financial commands.
 */
public final class JdbcMemberCardReader implements MemberCardReader {

    private static final Set<String> POINTS_KEYS = Set.of(
            "rulesSchemaVersion", "cashbackPercent", "maxRedemptionPercent", "pointsLifetimeDays");
    private static final Set<String> STAMP_KEYS = Set.of("rulesSchemaVersion", "threshold");

    private final TransactionTemplate transactions;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final WebCardTexts texts;

    public JdbcMemberCardReader(
            PlatformTransactionManager transactions,
            JdbcClient jdbc,
            ObjectMapper json,
            WebCardUiProperties copy) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setReadOnly(true);
        this.transactions = template;
        this.jdbc = jdbc;
        this.json = json;
        this.texts = new WebCardTexts(copy);
    }

    @Override
    public MemberCardView read(CustomerCardSubject subject) {
        return transactions.execute(status -> compose(load(subject)));
    }

    private CardFacts load(CustomerCardSubject subject) {
        Optional<OrganizationRow> organization = jdbc.sql("""
                select display_name, approval_status
                from organizations.organization
                where id = :organizationId
                """)
                .param("organizationId", subject.organizationId())
                .query((rs, row) -> new OrganizationRow(rs.getString("display_name"), rs.getString("approval_status")))
                .optional();
        Optional<MembershipRow> membership = jdbc.sql("""
                select m.state, c.status as customer_status
                from customers.membership m
                join customers.customer c on c.id = m.customer_id
                where m.organization_id = :organizationId
                  and m.id = :membershipId
                """)
                .param("organizationId", subject.organizationId())
                .param("membershipId", subject.membershipId())
                .query((rs, row) -> new MembershipRow(rs.getString("state"), rs.getString("customer_status")))
                .optional();
        Optional<ProgramRow> program = jdbc.sql("""
                select program_type, rules::text as rules_json
                from loyalty.program_version
                where organization_id = :organizationId
                order by version_number desc, id desc
                limit 1
                """)
                .param("organizationId", subject.organizationId())
                .query((rs, row) -> new ProgramRow(rs.getString("program_type"), rs.getString("rules_json")))
                .optional();
        List<AccountRow> accounts = jdbc.sql("""
                select asset_type, balance
                from loyalty.account
                where organization_id = :organizationId
                  and membership_id = :membershipId
                """)
                .param("organizationId", subject.organizationId())
                .param("membershipId", subject.membershipId())
                .query((rs, row) -> new AccountRow(rs.getString("asset_type"), rs.getLong("balance")))
                .list();
        Optional<CycleRow> cycle = jdbc.sql("""
                select progress, threshold
                from loyalty.stamp_cycle
                where organization_id = :organizationId
                  and membership_id = :membershipId
                  and status in ('OPEN', 'REOPENED')
                order by ordinal desc, id desc
                limit 1
                """)
                .param("organizationId", subject.organizationId())
                .param("membershipId", subject.membershipId())
                .query((rs, row) -> new CycleRow(rs.getLong("progress"), rs.getInt("threshold")))
                .optional();
        List<RewardRow> rewards = jdbc.sql("""
                select r.status, c.threshold
                from loyalty.reward r
                join loyalty.stamp_cycle c
                  on c.organization_id = r.organization_id
                 and c.membership_id = r.membership_id
                 and c.account_id = r.account_id
                 and c.id = r.stamp_cycle_id
                where r.organization_id = :organizationId
                  and r.membership_id = :membershipId
                order by case r.status when 'AVAILABLE' then 0 when 'REDEEMED' then 1 else 2 end,
                         r.issued_at, r.id
                """)
                .param("organizationId", subject.organizationId())
                .param("membershipId", subject.membershipId())
                .query((rs, row) -> new RewardRow(rs.getString("status"), rs.getInt("threshold")))
                .list();
        return new CardFacts(organization, membership, program, accounts, cycle, rewards);
    }

    private MemberCardView compose(CardFacts facts) {
        if (facts.organization().isEmpty() || facts.membership().isEmpty()) {
            return MemberCardView.notFound(texts.notFound());
        }
        OrganizationRow organization = facts.organization().get();
        MembershipRow membership = facts.membership().get();
        if (!"APPROVED".equals(organization.approvalStatus()) || !"ACTIVE".equals(membership.customerStatus())) {
            return MemberCardView.inactive(texts.inactive());
        }
        ParsedProgram program = parse(facts.program().orElse(null));
        if (program.invalid()) {
            return MemberCardView.error(texts.error());
        }
        Long points = balance(facts, "POINTS");
        Long stamps = balance(facts, "STAMPS");
        boolean frozen = "FROZEN".equals(membership.state());
        if (program.type() == null) {
            return storedWithoutActiveProgram(organization.displayName(), points, stamps, facts, frozen);
        }
        if ("POINTS".equals(program.type()) && points == null) {
            return incomplete(organization.displayName(), texts.programPoints(), texts.balanceNotOpen(), frozen);
        }
        if ("STAMPS".equals(program.type()) && stamps == null && facts.cycle().isEmpty()) {
            return incomplete(organization.displayName(), texts.programStamps(), texts.balanceNotOpen(), frozen);
        }
        return ready(organization.displayName(), program, points, stamps, facts, frozen);
    }

    private MemberCardView storedWithoutActiveProgram(
            String name, Long points, Long stamps, CardFacts facts, boolean frozen) {
        if (points == null && stamps == null) {
            return incomplete(name, null, texts.programNotConfigured(), frozen);
        }
        Long progress = facts.cycle().map(CycleRow::progress).orElse(stamps);
        Integer threshold = facts.cycle().map(CycleRow::threshold).orElse(null);
        return new MemberCardView(
                phase(frozen, false),
                name,
                null,
                texts.mechanicNotConfigured(),
                points,
                text(points),
                progress,
                threshold,
                stampText(progress, threshold),
                progressNote(progress, threshold),
                barPercent(progress, threshold),
                null,
                null,
                null,
                null,
                rewardLines(facts),
                true,
                true);
    }

    private MemberCardView ready(
            String name, ParsedProgram program, Long points, Long stamps, CardFacts facts, boolean frozen) {
        boolean stampsActive = "STAMPS".equals(program.type());
        Long progress = null;
        Integer threshold = null;
        if (stampsActive) {
            if (facts.cycle().isPresent()) {
                progress = facts.cycle().get().progress();
                threshold = facts.cycle().get().threshold();
            } else if (program.stampThreshold() != null) {
                progress = stamps;
                threshold = program.stampThreshold();
            }
        }
        Long historicalPoints = stampsActive ? points : null;
        Long historicalStamps = stampsActive ? null : stamps;
        Long shownProgress = stampsActive ? progress : facts.cycle().map(CycleRow::progress).orElse(null);
        Integer shownThreshold = stampsActive ? threshold : facts.cycle().map(CycleRow::threshold).orElse(null);
        if (!stampsActive && historicalStamps != null && shownProgress == null) {
            shownProgress = historicalStamps;
        }
        return new MemberCardView(
                phase(frozen, true),
                name,
                stampsActive ? texts.programStamps() : texts.programPoints(),
                frozen ? texts.frozen() : null,
                stampsActive ? null : points,
                stampsActive ? null : text(points),
                stampsActive ? shownProgress : null,
                stampsActive ? shownThreshold : null,
                stampsActive ? stampText(shownProgress, shownThreshold) : null,
                stampsActive ? progressNote(shownProgress, shownThreshold) : null,
                stampsActive ? barPercent(shownProgress, shownThreshold) : null,
                historicalPoints,
                text(historicalPoints),
                historicalStamps,
                text(historicalStamps),
                rewardLines(facts),
                true,
                true);
    }

    private static MemberCardView incomplete(String name, String programLine, String notice, boolean frozen) {
        return new MemberCardView(
                phase(frozen, false),
                name,
                programLine,
                notice,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(),
                false,
                true);
    }

    private static String phase(boolean frozen, boolean ready) {
        if (frozen) {
            return "frozen";
        }
        return ready ? "ready" : "incomplete";
    }

    private ParsedProgram parse(ProgramRow program) {
        if (program == null) {
            return new ParsedProgram(null, null, false);
        }
        try {
            JsonNode node = json.readTree(program.rulesJson());
            if (node == null || !node.isObject() || !exactKeys(node, "STAMPS".equals(program.type()) ? STAMP_KEYS : POINTS_KEYS)) {
                return new ParsedProgram(program.type(), null, true);
            }
            if (!node.path("rulesSchemaVersion").isIntegralNumber() || node.path("rulesSchemaVersion").intValue() != 1) {
                return new ParsedProgram(program.type(), null, true);
            }
            if ("STAMPS".equals(program.type())) {
                JsonNode threshold = node.path("threshold");
                if (!threshold.isIntegralNumber() || threshold.intValue() <= 0) {
                    return new ParsedProgram(program.type(), null, true);
                }
                return new ParsedProgram("STAMPS", threshold.intValue(), false);
            }
            if ("POINTS".equals(program.type())
                    && integral(node, "cashbackPercent")
                    && integral(node, "maxRedemptionPercent")
                    && integral(node, "pointsLifetimeDays")) {
                return new ParsedProgram("POINTS", null, false);
            }
            return new ParsedProgram(program.type(), null, true);
        } catch (RuntimeException ex) {
            return new ParsedProgram(program.type(), null, true);
        }
    }

    private static boolean exactKeys(JsonNode node, Set<String> allowed) {
        int seen = 0;
        for (var field : node.properties()) {
            seen++;
            if (!allowed.contains(field.getKey())) {
                return false;
            }
        }
        return seen == allowed.size();
    }

    private static boolean integral(JsonNode node, String field) {
        return node.path(field).isIntegralNumber();
    }

    private static Long balance(CardFacts facts, String assetType) {
        return facts.accounts().stream()
                .filter(account -> assetType.equals(account.assetType()))
                .map(AccountRow::balance)
                .findFirst()
                .orElse(null);
    }

    private List<MemberCardView.RewardLine> rewardLines(CardFacts facts) {
        return facts.rewards().stream()
                .map(reward -> new MemberCardView.RewardLine(
                        reward.status(),
                        texts.status(reward.status()),
                        texts.rewardLabel(reward.threshold())))
                .toList();
    }

    private static String text(Long amount) {
        return amount == null ? null : Long.toString(amount);
    }

    private static Integer barPercent(Long progress, Integer threshold) {
        if (progress == null || threshold == null || threshold <= 0) {
            return null;
        }
        long bounded = Math.max(0L, Math.min(progress, threshold.longValue()));
        return (int) (bounded * 100 / threshold);
    }

    private String stampText(Long progress, Integer threshold) {
        if (progress == null) {
            return null;
        }
        if (threshold == null || threshold <= 0) {
            return Long.toString(progress);
        }
        return texts.progress(progress, threshold);
    }

    private String progressNote(Long progress, Integer threshold) {
        if (progress == null || threshold == null || threshold <= 0) {
            return null;
        }
        return texts.rewardProgress(threshold.longValue() - progress);
    }

    private record CardFacts(
            Optional<OrganizationRow> organization,
            Optional<MembershipRow> membership,
            Optional<ProgramRow> program,
            List<AccountRow> accounts,
            Optional<CycleRow> cycle,
            List<RewardRow> rewards) {
    }

    private record OrganizationRow(String displayName, String approvalStatus) {
    }

    private record MembershipRow(String state, String customerStatus) {
    }

    private record ProgramRow(String type, String rulesJson) {
    }

    private record AccountRow(String assetType, long balance) {
    }

    private record CycleRow(long progress, int threshold) {
    }

    private record RewardRow(String status, int threshold) {
    }

    private record ParsedProgram(String type, Integer stampThreshold, boolean invalid) {
    }
}
