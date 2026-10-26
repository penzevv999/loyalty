package dev.loyalty.platform.customer;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "loyalty.customer.ui")
public class CustomerUiProperties {

    private String pwaName = "Карта лояльности";
    private String pwaShortName = "Карта";
    private String joinTitle = "Регистрация";
    private String joinLead = "Укажите мобильный телефон. Код из SMS не нужен.";
    private String phoneLabel = "Телефон";
    private String phoneHint = "В международном формате, например +79990000000";
    private String consentLabel = "Соглашаюсь на обработку номера для карты этой кофейни";
    private String submit = "Получить карту";
    private String invalidPhone = "Проверьте номер. Нужен формат + и код страны.";
    private String consentRequired = "Нужно согласие, чтобы открыть карту.";
    private String unavailableTitle = "Регистрация недоступна";
    private String unavailable = "Эта ссылка сейчас не открывает регистрацию.";
    private String recoveryTitle = "Восстановление";
    private String recoveryLead = "Введите резервный код. Номер телефона доступ не восстанавливает.";
    private String recoveryLabel = "Резервный код";
    private String recoverySubmit = "Открыть карту";
    private String recoveryFailed = "Код не подошёл.";
    private String recoveryIssuedTitle = "Сохраните резервный код";
    private String recoverySave = "Запишите код отдельно от телефона. Он показывается один раз.";
    private String continueTitle = "Продолжить";
    private String continueLead = "Сессия обновится на этом устройстве.";
    private String continueSubmit = "Открыть карту";
    private String logout = "Выйти";
    private String recoverLink = "Восстановить доступ";
    private String error = "Не удалось завершить действие. Попробуйте ещё раз.";

    public String getPwaName() { return pwaName; }
    public void setPwaName(String pwaName) { this.pwaName = pwaName; }
    public String getPwaShortName() { return pwaShortName; }
    public void setPwaShortName(String pwaShortName) { this.pwaShortName = pwaShortName; }
    public String getJoinTitle() { return joinTitle; }
    public void setJoinTitle(String joinTitle) { this.joinTitle = joinTitle; }
    public String getJoinLead() { return joinLead; }
    public void setJoinLead(String joinLead) { this.joinLead = joinLead; }
    public String getPhoneLabel() { return phoneLabel; }
    public void setPhoneLabel(String phoneLabel) { this.phoneLabel = phoneLabel; }
    public String getPhoneHint() { return phoneHint; }
    public void setPhoneHint(String phoneHint) { this.phoneHint = phoneHint; }
    public String getConsentLabel() { return consentLabel; }
    public void setConsentLabel(String consentLabel) { this.consentLabel = consentLabel; }
    public String getSubmit() { return submit; }
    public void setSubmit(String submit) { this.submit = submit; }
    public String getInvalidPhone() { return invalidPhone; }
    public void setInvalidPhone(String invalidPhone) { this.invalidPhone = invalidPhone; }
    public String getConsentRequired() { return consentRequired; }
    public void setConsentRequired(String consentRequired) { this.consentRequired = consentRequired; }
    public String getUnavailableTitle() { return unavailableTitle; }
    public void setUnavailableTitle(String unavailableTitle) { this.unavailableTitle = unavailableTitle; }
    public String getUnavailable() { return unavailable; }
    public void setUnavailable(String unavailable) { this.unavailable = unavailable; }
    public String getRecoveryTitle() { return recoveryTitle; }
    public void setRecoveryTitle(String recoveryTitle) { this.recoveryTitle = recoveryTitle; }
    public String getRecoveryLead() { return recoveryLead; }
    public void setRecoveryLead(String recoveryLead) { this.recoveryLead = recoveryLead; }
    public String getRecoveryLabel() { return recoveryLabel; }
    public void setRecoveryLabel(String recoveryLabel) { this.recoveryLabel = recoveryLabel; }
    public String getRecoverySubmit() { return recoverySubmit; }
    public void setRecoverySubmit(String recoverySubmit) { this.recoverySubmit = recoverySubmit; }
    public String getRecoveryFailed() { return recoveryFailed; }
    public void setRecoveryFailed(String recoveryFailed) { this.recoveryFailed = recoveryFailed; }
    public String getRecoveryIssuedTitle() { return recoveryIssuedTitle; }
    public void setRecoveryIssuedTitle(String recoveryIssuedTitle) { this.recoveryIssuedTitle = recoveryIssuedTitle; }
    public String getRecoverySave() { return recoverySave; }
    public void setRecoverySave(String recoverySave) { this.recoverySave = recoverySave; }
    public String getContinueTitle() { return continueTitle; }
    public void setContinueTitle(String continueTitle) { this.continueTitle = continueTitle; }
    public String getContinueLead() { return continueLead; }
    public void setContinueLead(String continueLead) { this.continueLead = continueLead; }
    public String getContinueSubmit() { return continueSubmit; }
    public void setContinueSubmit(String continueSubmit) { this.continueSubmit = continueSubmit; }
    public String getLogout() { return logout; }
    public void setLogout(String logout) { this.logout = logout; }
    public String getRecoverLink() { return recoverLink; }
    public void setRecoverLink(String recoverLink) { this.recoverLink = recoverLink; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
}
