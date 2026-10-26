package dev.loyalty.platform.customerqr;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.ModelAndView;

/**
 * Staff QR verification. {@code organizationId} and {@code membershipId} in the body
 * are not read: the membership comes from the consumed presentation, and the staff
 * principal comes from the bearer StaffSession.
 */
@Controller
public class StaffQrController {

    private final CustomerQrService qr;
    private final StaffScannerProperties properties;

    public StaffQrController(CustomerQrService qr, StaffScannerProperties properties) {
        this.qr = qr;
        this.properties = properties;
    }

    @GetMapping("/staff/qr")
    public ModelAndView scanner(Authentication authentication) {
        if (!properties.getQrScan().isEnabled()) {
            throw DomainFailure.of(404, "QR_DISABLED", "QR scanning is disabled");
        }
        StaffPrincipal principal = authentication != null && authentication.getPrincipal() instanceof StaffPrincipal staff
                ? staff
                : null;
        ModelAndView model = new ModelAndView("staff/qr-scanner");
        model.addObject("ui", properties.getQrScan().getUi());
        model.addObject("locations", qr.locations(principal));
        return model;
    }

    @PostMapping("/staff/qr/verify")
    @ResponseBody
    public ResponseEntity<CustomerQrService.Scan> verify(@RequestBody VerifyRequest request, Authentication authentication) {
        StaffPrincipal principal = authentication != null && authentication.getPrincipal() instanceof StaffPrincipal staff
                ? staff
                : null;
        CustomerQrService.Scan scan = qr.consume(principal, request == null ? null : request.payload(), request == null ? null : request.locationId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(scan);
    }

    /**
     * Extra identifiers are accepted and ignored so a client cannot aim the scan
     * at a chosen membership.
     */
    public record VerifyRequest(String payload, UUID locationId, UUID organizationId, UUID membershipId) {
    }
}
