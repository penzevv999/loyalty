package dev.loyalty.platform.staffbrowser;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Browser workplace for an existing staff account. Production stays off until this flag is set.
 * The bearer StaffSession API does not read this flag.
 */
@ConfigurationProperties(prefix = "loyalty.staff.browser")
public class StaffBrowserProperties {

    private boolean enabled;
    private boolean cookieSecure = true;
    private Duration idleTimeout = Duration.ofMinutes(30);
    private final Ui ui = new Ui();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isCookieSecure() {
        return cookieSecure;
    }

    public void setCookieSecure(boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    public Duration getIdleTimeout() {
        return idleTimeout;
    }

    public void setIdleTimeout(Duration idleTimeout) {
        this.idleTimeout = idleTimeout;
    }

    public Ui getUi() {
        return ui;
    }

    public static class Ui {

        private String title = "Вход бариста";
        private String lead = "Войдите, чтобы открыть смену и сканер карт.";
        private String username = "Имя пользователя";
        private String password = "Пароль";
        private String submit = "Войти";
        private String failure = "Не удалось войти. Проверьте данные или попробуйте позже.";
        private String workspaceTitle = "Смена";
        private String role = "Бариста";
        private String locationLabel = "Точка";
        private String chooseLocation = "Выберите точку";
        private String chooseSubmit = "Работать здесь";
        private String noLocation = "Нет доступной точки. Сканер закрыт, пока администратор не назначит точку.";
        private String locationDenied = "Эта точка недоступна.";
        private String selectionInvalid = "Прежняя точка недоступна. Выберите точку снова.";
        private String scan = "Сканировать карту";
        private String logout = "Выйти";
        private String sessionStatus = "Смена активна ещё {minutes} мин";
        private String sessionEnded = "Сессия закончилась. Войдите снова.";
        private String severalOrganizations = "Выберите точку";

        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getLead() { return lead; }
        public void setLead(String lead) { this.lead = lead; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getSubmit() { return submit; }
        public void setSubmit(String submit) { this.submit = submit; }
        public String getFailure() { return failure; }
        public void setFailure(String failure) { this.failure = failure; }
        public String getWorkspaceTitle() { return workspaceTitle; }
        public void setWorkspaceTitle(String workspaceTitle) { this.workspaceTitle = workspaceTitle; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        public String getLocationLabel() { return locationLabel; }
        public void setLocationLabel(String locationLabel) { this.locationLabel = locationLabel; }
        public String getChooseLocation() { return chooseLocation; }
        public void setChooseLocation(String chooseLocation) { this.chooseLocation = chooseLocation; }
        public String getChooseSubmit() { return chooseSubmit; }
        public void setChooseSubmit(String chooseSubmit) { this.chooseSubmit = chooseSubmit; }
        public String getNoLocation() { return noLocation; }
        public void setNoLocation(String noLocation) { this.noLocation = noLocation; }
        public String getLocationDenied() { return locationDenied; }
        public void setLocationDenied(String locationDenied) { this.locationDenied = locationDenied; }
        public String getSelectionInvalid() { return selectionInvalid; }
        public void setSelectionInvalid(String selectionInvalid) { this.selectionInvalid = selectionInvalid; }
        public String getScan() { return scan; }
        public void setScan(String scan) { this.scan = scan; }
        public String getLogout() { return logout; }
        public void setLogout(String logout) { this.logout = logout; }
        public String getSessionStatus() { return sessionStatus; }
        public void setSessionStatus(String sessionStatus) { this.sessionStatus = sessionStatus; }
        public String getSessionEnded() { return sessionEnded; }
        public void setSessionEnded(String sessionEnded) { this.sessionEnded = sessionEnded; }
        public String getSeveralOrganizations() { return severalOrganizations; }
        public void setSeveralOrganizations(String severalOrganizations) { this.severalOrganizations = severalOrganizations; }
    }
}
