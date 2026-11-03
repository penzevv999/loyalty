package dev.loyalty.platform.customerqr;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
import dev.loyalty.platform.staffbrowser.StaffBrowserProperties;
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

    public StaffQrController(CustomerQrService qr, StaffScannerProperties properties, StaffBrowserProperties browser) {
        this.qr = qr;
        this.properties = properties;
        this.browser = browser;
    }

    @GetMapping("/staff/qr")
    public ModelAndView scanner(Authentication authentication, CsrfToken csrf) {
        if (!properties.getQrScan().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR scanning is disabled");
        }
        StaffPrincipal principal = principal(authentication);
        ModelAndView model = new ModelAndView("staff/qr-scanner");
        model.addObject("ui", properties.getQrScan().getUi());
        model.addObject("browser", browser.getUi());
        model.addObject("locations", qr.locations(principal));
        model.addObject("csrf", csrf);
        model.addObject("browserEnabled", browser.isEnabled());
        return model;
    }

    @PostMapping("/staff/qr/verify")
    @ResponseBody
    public ResponseEntity<CustomerQrService.Scan> verify(@RequestBody VerifyRequest request, Authentication authentication) {
        return verified(request, principal(authentication));
    }

    /**
     * Cookie session only. CSRF is required by the browser security chain.
     * The body location is checked again by the existing consume rules; it is not trusted by itself.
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
        return verified(request, principal(authentication));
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

    /**
     * Extra identifiers are accepted and ignored so a client cannot aim the scan
     * at a chosen membership.
     */
    public record VerifyRequest(String payload, UUID locationId, UUID organizationId, UUID membershipId) {
    }
}
