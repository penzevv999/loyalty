package dev.loyalty.platform.customerqr;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
import dev.loyalty.platform.staffbrowser.StaffBrowserProperties;
import dev.loyalty.platform.staffbrowser.StaffBrowserService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.ModelAndView;

/**
 * Staff QR verification. {@code organizationId} and {@code membershipId} in the body
 * are not read: the membership comes from the consumed presentation, and the staff
 * principal comes from the bearer StaffSession on verify, or from the browser cookie on scan.
 * The scan route does not accept the bearer header: the browser must not see that secret.
 */
@Controller
public class StaffQrController {

    private final CustomerQrService qr;
    private final StaffScannerProperties properties;
    private final StaffBrowserProperties browser;
    private final StaffBrowserService browserSessions;
    private final PurchasePageCopy purchaseCopy;
    private final boolean manualPurchase;

    public StaffQrController(
            CustomerQrService qr,
            StaffScannerProperties properties,
            StaffBrowserProperties browser,
            StaffBrowserService browserSessions,
            PurchasePageCopy purchaseCopy,
            @Value("${loyalty.purchase.manual.enabled:false}") boolean manualPurchase) {
        this.qr = qr;
        this.properties = properties;
        this.browser = browser;
        this.browserSessions = browserSessions;
        this.purchaseCopy = purchaseCopy;
        this.manualPurchase = manualPurchase;
    }

    @GetMapping("/staff/qr")
    public ModelAndView scanner(Authentication authentication, CsrfToken csrf) {
        if (!properties.getQrScan().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR scanning is disabled");
        }
        StaffPrincipal principal = principal(authentication);
        boolean browserSession = browser.isEnabled() && browserPrincipal(authentication);
        ModelAndView model = new ModelAndView("staff/qr-scanner");
        model.addObject("ui", properties.getQrScan().getUi());
        model.addObject("browser", browser.getUi());
        model.addObject("csrf", csrf);
        model.addObject("browserEnabled", browser.isEnabled());
        model.addObject("browserSession", browserSession);
        model.addObject("manualPurchase", manualPurchase && browserSession);
        model.addObject("purchaseUi", purchaseCopy);
        if (browserSession) {
            model.addObject("selectedPlace", browserSessions.selectedScanPlace(principal).orElse(null));
            model.addObject("locations", java.util.List.of());
        } else {
            model.addObject("selectedPlace", null);
            model.addObject("locations", qr.locations(principal));
        }
        return model;
    }

    @PostMapping("/staff/qr/verify")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> verify(@RequestBody VerifyRequest request, Authentication authentication) {
        return verified(request, principal(authentication));
    }

    /**
     * Cookie session only. CSRF is required by the browser security chain.
     * The workplace location is the saved browser choice, checked again before consume.
     * A body location id may only repeat that choice. It cannot move the scan.
     */
    @PostMapping("/staff/qr/scan")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> scan(@RequestBody VerifyRequest request, Authentication authentication) {
        if (!browser.isEnabled()) {
            throw DomainFailure.of(404, "BROWSER_DISABLED", "Staff browser is disabled");
        }
        if (authentication == null || !StaffBrowserCookies.CREDENTIALS.equals(authentication.getCredentials())) {
            throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
        }
        StaffPrincipal principal = principal(authentication);
        UUID locationId = browserSessions.requireScanLocation(
                principal, request == null ? null : request.locationId());
        CustomerQrService.Scan scan = qr.consume(
                principal,
                request == null ? null : request.payload(),
                locationId,
                manualPurchase);
        return json(scan);
    }

    private ResponseEntity<Map<String, Object>> verified(VerifyRequest request, StaffPrincipal principal) {
        return json(qr.consume(
                principal,
                request == null ? null : request.payload(),
                request == null ? null : request.locationId()));
    }

    private static ResponseEntity<Map<String, Object>> json(CustomerQrService.Scan scan) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("identified", scan.identified());
        body.put("membershipId", scan.membershipId());
        body.put("organizationId", scan.organizationId());
        body.put("membershipState", scan.membershipState());
        body.put("locationId", scan.locationId());
        body.put("organizationName", scan.organizationName());
        if (scan.purchaseAuthorizationId() != null) {
            body.put("purchaseAuthorizationId", scan.purchaseAuthorizationId());
            body.put("purchaseExpiresAt", scan.purchaseExpiresAt());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static StaffPrincipal principal(Authentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof StaffPrincipal staff ? staff : null;
    }

    private static boolean browserPrincipal(Authentication authentication) {
        return authentication != null && StaffBrowserCookies.CREDENTIALS.equals(authentication.getCredentials());
    }

    /**
     * Extra identifiers are accepted and ignored so a client cannot aim the scan
     * at a chosen membership.
     */
    public record VerifyRequest(String payload, UUID locationId, UUID organizationId, UUID membershipId) {
    }
}
