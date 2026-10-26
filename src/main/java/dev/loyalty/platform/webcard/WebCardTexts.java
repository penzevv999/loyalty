package dev.loyalty.platform.webcard;

/**
 * Fills the known placeholders in configured copy. The template is not a format string,
 * and this class does not HTML-escape: Thymeleaf {@code th:text} does that at render time.
 */
public final class WebCardTexts {

    private final WebCardUiProperties ui;

    public WebCardTexts(WebCardUiProperties ui) {
        this.ui = ui;
    }

    public String progress(long progress, int threshold) {
        return token(token(ui.getMessages().getProgress(), "{progress}", pad(progress)), "{threshold}", pad(threshold));
    }

    public String rewardProgress(long remaining) {
        return token(ui.getMessages().getRewardProgress(), "{remaining}", Long.toString(Math.max(0L, remaining)));
    }

    public String rewardLabel(int threshold) {
        return token(ui.getMessages().getRewardLabel(), "{threshold}", Integer.toString(threshold));
    }

    public String status(String status) {
        return switch (status == null ? "" : status) {
            case "AVAILABLE" -> blankToNull(ui.getRewardStatus().getAvailable());
            case "REDEEMED" -> blankToNull(ui.getRewardStatus().getRedeemed());
            case "REVOKED" -> blankToNull(ui.getRewardStatus().getRevoked());
            default -> blankToNull(ui.getRewardStatus().getUnknown());
        };
    }

    public String programPoints() {
        return blankToNull(ui.getLabels().getProgramPoints());
    }

    public String programStamps() {
        return blankToNull(ui.getLabels().getProgramStamps());
    }

    public String balanceNotOpen() {
        return blankToNull(ui.getMessages().getBalanceNotOpen());
    }

    public String programNotConfigured() {
        return blankToNull(ui.getMessages().getProgramNotConfigured());
    }

    public String mechanicNotConfigured() {
        return blankToNull(ui.getMessages().getMechanicNotConfigured());
    }

    public String frozen() {
        return blankToNull(ui.getMessages().getFrozen());
    }

    public String notFound() {
        return blankToNull(ui.getMessages().getNotFound());
    }

    public String inactive() {
        return blankToNull(ui.getMessages().getInactive());
    }

    public String error() {
        return blankToNull(ui.getMessages().getError());
    }

    private static String token(String template, String token, String value) {
        if (template == null) {
            return "";
        }
        return template.replace(token, value);
    }

    private static String pad(long value) {
        if (value < 0 || value > 99) {
            return Long.toString(value);
        }
        return "%02d".formatted(value);
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }
}
