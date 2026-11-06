package dev.loyalty.platform.purchase;

import dev.loyalty.platform.customerqr.PurchasePageCopy;
import org.springframework.stereotype.Component;

@Component
public class ManualPurchasePageCopy implements PurchasePageCopy {

    private final ManualPurchaseProperties.Ui ui;

    public ManualPurchasePageCopy(ManualPurchaseProperties properties) {
        this.ui = properties.getUi();
    }

    @Override
    public String getAmountLabel() {
        return ui.getAmountLabel();
    }

    @Override
    public String getConfirm() {
        return ui.getConfirm();
    }

    @Override
    public String getCancel() {
        return ui.getCancel();
    }

    @Override
    public String getRemaining() {
        return ui.getRemaining();
    }

    @Override
    public String getSuccess() {
        return ui.getSuccess();
    }

    @Override
    public String getAmountResult() {
        return ui.getAmountResult();
    }

    @Override
    public String getPointsResult() {
        return ui.getPointsResult();
    }

    @Override
    public String getStampsResult() {
        return ui.getStampsResult();
    }

    @Override
    public String getBalanceResult() {
        return ui.getBalanceResult();
    }

    @Override
    public String getExpired() {
        return ui.getExpired();
    }

    @Override
    public String getRejected() {
        return ui.getRejected();
    }

    @Override
    public String getLimit() {
        return ui.getLimit();
    }

    @Override
    public String getPolicy() {
        return ui.getPolicy();
    }

    @Override
    public String getNextCustomer() {
        return ui.getNextCustomer();
    }
}
