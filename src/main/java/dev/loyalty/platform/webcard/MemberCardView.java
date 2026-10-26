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

    static MemberCardView notFound() {
        return bare("not-found", null, "Карта не найдена.");
    }

    static MemberCardView inactive() {
        return bare("inactive", null, "Эта карта сейчас недоступна.");
    }

    static MemberCardView error() {
        return bare("error", null, "Не удалось показать карту. Обновите страницу чуть позже.");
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
                List.of(),
                false,
                false);
    }
}
