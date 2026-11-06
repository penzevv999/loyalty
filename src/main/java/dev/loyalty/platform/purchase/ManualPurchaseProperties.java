package dev.loyalty.platform.purchase;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Manual staff-attested purchases stay off until this flag is set.
 * Customer QR and the bearer scanner do not read it.
 */
@ConfigurationProperties(prefix = "loyalty.purchase.manual")
public class ManualPurchaseProperties {

    private boolean enabled;
    private final Ui ui = new Ui();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Ui getUi() {
        return ui;
    }

    public static class Ui {
        private String amountLabel = "Сумма оплаченного чека, ₽";
        private String confirm = "Подтвердить покупку";
        private String cancel = "Отмена";
        private String remaining = "Разрешение действует ещё {seconds} с";
        private String success = "Покупка проведена";
        private String amountResult = "Сумма";
        private String pointsResult = "Начислено баллов";
        private String stampsResult = "Начислено штампов";
        private String balanceResult = "Баланс";
        private String expired = "Время разрешения вышло. Отсканируйте карту снова.";
        private String rejected = "Покупка не проведена";
        private String limit = "Сумма не проходит ограничение этой кофейни";
        private String policy = "Ручные покупки для этой кофейни не настроены";
        private String nextCustomer = "Следующий клиент";

        public String getAmountLabel() {
            return amountLabel;
        }

        public void setAmountLabel(String amountLabel) {
            this.amountLabel = amountLabel;
        }

        public String getConfirm() {
            return confirm;
        }

        public void setConfirm(String confirm) {
            this.confirm = confirm;
        }

        public String getCancel() {
            return cancel;
        }

        public void setCancel(String cancel) {
            this.cancel = cancel;
        }

        public String getRemaining() {
            return remaining;
        }

        public void setRemaining(String remaining) {
            this.remaining = remaining;
        }

        public String getSuccess() {
            return success;
        }

        public void setSuccess(String success) {
            this.success = success;
        }

        public String getAmountResult() {
            return amountResult;
        }

        public void setAmountResult(String amountResult) {
            this.amountResult = amountResult;
        }

        public String getPointsResult() {
            return pointsResult;
        }

        public void setPointsResult(String pointsResult) {
            this.pointsResult = pointsResult;
        }

        public String getStampsResult() {
            return stampsResult;
        }

        public void setStampsResult(String stampsResult) {
            this.stampsResult = stampsResult;
        }

        public String getBalanceResult() {
            return balanceResult;
        }

        public void setBalanceResult(String balanceResult) {
            this.balanceResult = balanceResult;
        }

        public String getExpired() {
            return expired;
        }

        public void setExpired(String expired) {
            this.expired = expired;
        }

        public String getRejected() {
            return rejected;
        }

        public void setRejected(String rejected) {
            this.rejected = rejected;
        }

        public String getLimit() {
            return limit;
        }

        public void setLimit(String limit) {
            this.limit = limit;
        }

        public String getPolicy() {
            return policy;
        }

        public void setPolicy(String policy) {
            this.policy = policy;
        }

        public String getNextCustomer() {
            return nextCustomer;
        }

        public void setNextCustomer(String nextCustomer) {
            this.nextCustomer = nextCustomer;
        }
    }
}
