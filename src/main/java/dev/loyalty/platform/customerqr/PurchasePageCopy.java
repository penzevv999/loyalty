package dev.loyalty.platform.customerqr;

/**
 * Configurable purchase-form copy. The scanner page does not own the purchase module.
 */
public interface PurchasePageCopy {

    String getAmountLabel();

    String getConfirm();

    String getCancel();

    String getRemaining();

    String getSuccess();

    String getAmountResult();

    String getPointsResult();

    String getStampsResult();

    String getBalanceResult();

    String getExpired();

    String getRejected();

    String getLimit();

    String getPolicy();

    String getNextCustomer();
}
