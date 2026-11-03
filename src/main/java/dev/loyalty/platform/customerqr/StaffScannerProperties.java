package dev.loyalty.platform.customerqr;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "loyalty.staff")
public class StaffScannerProperties {

    private final QrScan qrScan = new QrScan();

    public QrScan getQrScan() {
        return qrScan;
    }

    public static class QrScan {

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
    }

    public static class Ui {

        private String title = "Сканер";
        private String lead = "Считайте QR-код карты на выбранной точке.";
        private String startCamera = "Включить камеру";
        private String stopCamera = "Остановить камеру";
        private String locationLabel = "Точка";
        private String manualLabel = "Код со сканера";
        private String manualSubmit = "Проверить";
        private String success = "Клиент подтверждён";
        private String rejected = "Код не принят";
        private String expired = "Срок кода истёк";
        private String consumed = "Код уже использован";
        private String revoked = "Код отозван";
        private String inactive = "Участие недоступно";
        private String disabled = "Сканер выключен";
        private String next = "Следующий код";
        private String cameraUnavailable = "Камера недоступна. Можно ввести код со сканера.";
        private String membershipLabel = "Участие";
        private String organizationLabel = "Кофейня";
        private String logout = "Выйти";
        private String back = "К смене";
        private String sessionEnded = "Сессия закончилась. Войдите снова.";

        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getLead() { return lead; }
        public void setLead(String lead) { this.lead = lead; }
        public String getStartCamera() { return startCamera; }
        public void setStartCamera(String startCamera) { this.startCamera = startCamera; }
        public String getStopCamera() { return stopCamera; }
        public void setStopCamera(String stopCamera) { this.stopCamera = stopCamera; }
        public String getLocationLabel() { return locationLabel; }
        public void setLocationLabel(String locationLabel) { this.locationLabel = locationLabel; }
        public String getManualLabel() { return manualLabel; }
        public void setManualLabel(String manualLabel) { this.manualLabel = manualLabel; }
        public String getManualSubmit() { return manualSubmit; }
        public void setManualSubmit(String manualSubmit) { this.manualSubmit = manualSubmit; }
        public String getSuccess() { return success; }
        public void setSuccess(String success) { this.success = success; }
        public String getRejected() { return rejected; }
        public void setRejected(String rejected) { this.rejected = rejected; }
        public String getExpired() { return expired; }
        public void setExpired(String expired) { this.expired = expired; }
        public String getConsumed() { return consumed; }
        public void setConsumed(String consumed) { this.consumed = consumed; }
        public String getRevoked() { return revoked; }
        public void setRevoked(String revoked) { this.revoked = revoked; }
        public String getInactive() { return inactive; }
        public void setInactive(String inactive) { this.inactive = inactive; }
        public String getDisabled() { return disabled; }
        public void setDisabled(String disabled) { this.disabled = disabled; }
        public String getNext() { return next; }
        public void setNext(String next) { this.next = next; }
        public String getCameraUnavailable() { return cameraUnavailable; }
        public void setCameraUnavailable(String cameraUnavailable) { this.cameraUnavailable = cameraUnavailable; }
        public String getMembershipLabel() { return membershipLabel; }
        public void setMembershipLabel(String membershipLabel) { this.membershipLabel = membershipLabel; }
        public String getOrganizationLabel() { return organizationLabel; }
        public void setOrganizationLabel(String organizationLabel) { this.organizationLabel = organizationLabel; }
        public String getLogout() { return logout; }
        public void setLogout(String logout) { this.logout = logout; }
        public String getBack() { return back; }
        public void setBack(String back) { this.back = back; }
        public String getSessionEnded() { return sessionEnded; }
        public void setSessionEnded(String sessionEnded) { this.sessionEnded = sessionEnded; }
    }
}
