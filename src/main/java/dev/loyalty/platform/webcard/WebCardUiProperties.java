package dev.loyalty.platform.webcard;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Static copy for the loyalty card. Operators override it with an external YAML file;
 * the values are display text and never balances, identifiers, or credentials.
 */
@ConfigurationProperties(prefix = "loyalty.web-card.ui")
public class WebCardUiProperties {

    private String pageTitle = "Карта лояльности";
    private String footer = "Карта обновляется после покупки";
    private final Labels labels = new Labels();
    private final Messages messages = new Messages();
    private final RewardStatus rewardStatus = new RewardStatus();
    private final Accessibility accessibility = new Accessibility();

    public String getPageTitle() {
        return pageTitle;
    }

    public void setPageTitle(String pageTitle) {
        this.pageTitle = pageTitle;
    }

    public String getFooter() {
        return footer;
    }

    public void setFooter(String footer) {
        this.footer = footer;
    }

    public Labels getLabels() {
        return labels;
    }

    public Messages getMessages() {
        return messages;
    }

    public RewardStatus getRewardStatus() {
        return rewardStatus;
    }

    public Accessibility getAccessibility() {
        return accessibility;
    }

    public static class Labels {

        private String eyebrow = "КАРТА ЛОЯЛЬНОСТИ";
        private String points = "Баллы";
        private String purchaseCount = "Кол-во покупок";
        private String rewards = "Мои награды";
        private String historicalStamps = "Сохранённые штампы";
        private String programPoints = "Программа: баллы";
        private String programStamps = "Программа: штампы";
        private String qrHeading = "QR для кассы";

        public String getEyebrow() {
            return eyebrow;
        }

        public void setEyebrow(String eyebrow) {
            this.eyebrow = eyebrow;
        }

        public String getPoints() {
            return points;
        }

        public void setPoints(String points) {
            this.points = points;
        }

        public String getPurchaseCount() {
            return purchaseCount;
        }

        public void setPurchaseCount(String purchaseCount) {
            this.purchaseCount = purchaseCount;
        }

        public String getRewards() {
            return rewards;
        }

        public void setRewards(String rewards) {
            this.rewards = rewards;
        }

        public String getHistoricalStamps() {
            return historicalStamps;
        }

        public void setHistoricalStamps(String historicalStamps) {
            this.historicalStamps = historicalStamps;
        }

        public String getProgramPoints() {
            return programPoints;
        }

        public void setProgramPoints(String programPoints) {
            this.programPoints = programPoints;
        }

        public String getProgramStamps() {
            return programStamps;
        }

        public void setProgramStamps(String programStamps) {
            this.programStamps = programStamps;
        }

        public String getQrHeading() {
            return qrHeading;
        }

        public void setQrHeading(String qrHeading) {
            this.qrHeading = qrHeading;
        }
    }

    public static class Messages {

        private String progress = "{progress} / {threshold}";
        private String rewardProgress = "Ещё {remaining} до следующей награды";
        private String emptyRewards = "Наград пока нет";
        private String qrPending = "QR-код появится здесь после подключения";
        private String qrShow = "Покажите код бариста";
        private String qrRemaining = "Осталось {seconds} с";
        private String qrRefreshing = "Обновляем код";
        private String qrOffline = "Нет соединения. Код обновится, когда связь вернётся.";
        private String qrSessionClosed = "Сессия карты недоступна. Откройте карту снова.";
        private String qrDisabled = "QR для кассы сейчас выключен.";
        private String qrUnavailable = "Сейчас нельзя показать код.";
        private String qrExpired = "Срок кода истёк.";
        private String balanceNotOpen = "Баланс ещё не открыт.";
        private String programNotConfigured = "Программа лояльности ещё не настроена.";
        private String mechanicNotConfigured = "Активная механика не настроена. Показаны только сохранённые значения.";
        private String frozen = "Участие приостановлено. Баланс виден, списание на кассе недоступно.";
        private String notFound = "Карта не найдена.";
        private String inactive = "Эта карта сейчас недоступна.";
        private String error = "Не удалось показать карту. Обновите страницу чуть позже.";
        private String offTitle = "Карта недоступна";
        private String off = "Страница карты выключена.";
        private String closedTitle = "Карта закрыта";
        private String closed = "Клиентская карта закрыта, пока нет входа для гостя.";
        private String rewardLabel = "Награда за {threshold} штампов";

        public String getProgress() {
            return progress;
        }

        public void setProgress(String progress) {
            this.progress = progress;
        }

        public String getRewardProgress() {
            return rewardProgress;
        }

        public void setRewardProgress(String rewardProgress) {
            this.rewardProgress = rewardProgress;
        }

        public String getEmptyRewards() {
            return emptyRewards;
        }

        public void setEmptyRewards(String emptyRewards) {
            this.emptyRewards = emptyRewards;
        }

        public String getQrPending() {
            return qrPending;
        }

        public void setQrPending(String qrPending) {
            this.qrPending = qrPending;
        }

        public String getQrShow() { return qrShow; }
        public void setQrShow(String qrShow) { this.qrShow = qrShow; }
        public String getQrRemaining() { return qrRemaining; }
        public void setQrRemaining(String qrRemaining) { this.qrRemaining = qrRemaining; }
        public String getQrRefreshing() { return qrRefreshing; }
        public void setQrRefreshing(String qrRefreshing) { this.qrRefreshing = qrRefreshing; }
        public String getQrOffline() { return qrOffline; }
        public void setQrOffline(String qrOffline) { this.qrOffline = qrOffline; }
        public String getQrSessionClosed() { return qrSessionClosed; }
        public void setQrSessionClosed(String qrSessionClosed) { this.qrSessionClosed = qrSessionClosed; }
        public String getQrDisabled() { return qrDisabled; }
        public void setQrDisabled(String qrDisabled) { this.qrDisabled = qrDisabled; }
        public String getQrUnavailable() { return qrUnavailable; }
        public void setQrUnavailable(String qrUnavailable) { this.qrUnavailable = qrUnavailable; }
        public String getQrExpired() { return qrExpired; }
        public void setQrExpired(String qrExpired) { this.qrExpired = qrExpired; }

        public String getBalanceNotOpen() {
            return balanceNotOpen;
        }

        public void setBalanceNotOpen(String balanceNotOpen) {
            this.balanceNotOpen = balanceNotOpen;
        }

        public String getProgramNotConfigured() {
            return programNotConfigured;
        }

        public void setProgramNotConfigured(String programNotConfigured) {
            this.programNotConfigured = programNotConfigured;
        }

        public String getMechanicNotConfigured() {
            return mechanicNotConfigured;
        }

        public void setMechanicNotConfigured(String mechanicNotConfigured) {
            this.mechanicNotConfigured = mechanicNotConfigured;
        }

        public String getFrozen() {
            return frozen;
        }

        public void setFrozen(String frozen) {
            this.frozen = frozen;
        }

        public String getNotFound() {
            return notFound;
        }

        public void setNotFound(String notFound) {
            this.notFound = notFound;
        }

        public String getInactive() {
            return inactive;
        }

        public void setInactive(String inactive) {
            this.inactive = inactive;
        }

        public String getError() {
            return error;
        }

        public void setError(String error) {
            this.error = error;
        }

        public String getOffTitle() {
            return offTitle;
        }

        public void setOffTitle(String offTitle) {
            this.offTitle = offTitle;
        }

        public String getOff() {
            return off;
        }

        public void setOff(String off) {
            this.off = off;
        }

        public String getClosedTitle() {
            return closedTitle;
        }

        public void setClosedTitle(String closedTitle) {
            this.closedTitle = closedTitle;
        }

        public String getClosed() {
            return closed;
        }

        public void setClosed(String closed) {
            this.closed = closed;
        }

        public String getRewardLabel() {
            return rewardLabel;
        }

        public void setRewardLabel(String rewardLabel) {
            this.rewardLabel = rewardLabel;
        }
    }

    public static class RewardStatus {

        private String available = "Доступна";
        private String redeemed = "Получена";
        private String revoked = "Аннулирована";
        private String unknown = "Неизвестный статус";

        public String getAvailable() {
            return available;
        }

        public void setAvailable(String available) {
            this.available = available;
        }

        public String getRedeemed() {
            return redeemed;
        }

        public void setRedeemed(String redeemed) {
            this.redeemed = redeemed;
        }

        public String getRevoked() {
            return revoked;
        }

        public void setRevoked(String revoked) {
            this.revoked = revoked;
        }

        public String getUnknown() {
            return unknown;
        }

        public void setUnknown(String unknown) {
            this.unknown = unknown;
        }
    }

    public static class Accessibility {

        private String stampProgress = "Прогресс покупок";

        public String getStampProgress() {
            return stampProgress;
        }

        public void setStampProgress(String stampProgress) {
            this.stampProgress = stampProgress;
        }
    }
}
