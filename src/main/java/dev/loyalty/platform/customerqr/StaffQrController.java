package dev.loyalty.platform.customerqr;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
import dev.loyalty.platform.staffbrowser.StaffBrowserProperties;
import dev.loyalty.platform.staffbrowser.StaffBrowserService;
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

    public StaffQrController(
            CustomerQrService qr,
            StaffScannerProperties properties,
            StaffBrowserProperties browser,
            StaffBrowserService browserSessions) {
        this.qr = qr;
        this.properties = properties;
        this.browser = browser;
        this.browserSessions = browserSessions;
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
    public ResponseEntity<CustomerQrService.Scan> verify(@RequestBody VerifyRequest request, Authentication authentication) {
        return verified(request, principal(authentication));
    }

    /**
     * Cookie session only. CSRF is required by the browser security chain.
     * The workplace location is the saved browser choice, checked again before consume.
     * A body location id may only repeat that choice. It cannot move the scan.
     */
    @PostMapping("/staff/qr/scan")
    @ResponseBody
    public ResponseEntity<CustomerQrService.Scan> scan(@RequestBody VerifyRequest request, Authentication authentication) {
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
                locationId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(scan);
    }

    private ResponseEntity<CustomerQrService.Scan> verified(VerifyRequest request, StaffPrincipal principal) {
        CustomerQrService.Scan scan = qr.consume(
                principal,
                request == null ? null : request.payload(),
                request == null ? null : request.locationId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(scan);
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
