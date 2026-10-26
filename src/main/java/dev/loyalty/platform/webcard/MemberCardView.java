package dev.loyalty.platform.webcard;

import java.util.List;

public record MemberCardView(
        String phase,
        String organizationName,
        String programLine,
        String notice,
        Long pointsAmount,
        String pointsText,
        Long stampProgress,
        Integer stampThreshold,
        String stampText,
        String progressNote,
        Integer stampBarPercent,
        Long historicalPoints,
        String historicalPointsText,
        Long historicalStamps,
        String historicalStampsText,
        List<RewardLine> rewards,
        boolean showRewards,
        boolean showQr) {

    public record RewardLine(String status, String statusText, String label) {
    }

    static MemberCardView notFound(String notice) {
        return bare("not-found", null, notice);
    }

    static MemberCardView inactive(String notice) {
        return bare("inactive", null, notice);
    }

    static MemberCardView error(String notice) {
        return bare("error", null, notice);
    }

    private static MemberCardView bare(String phase, String organizationName, String notice) {
        return new MemberCardView(
                phase,
                organizationName,
                null,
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
                false);
    }
}
