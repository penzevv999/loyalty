package dev.loyalty.platform.purchase;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import dev.loyalty.platform.staffbrowser.StaffBrowserCookies;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Browser purchase routes. A bearer StaffSession is not accepted here, and the body
 * cannot choose a membership, organization, or location.
 */
@Controller
public class ManualPurchaseController {

    private final ManualPurchaseService purchases;

    public ManualPurchaseController(ManualPurchaseService purchases) {
        this.purchases = purchases;
    }

    @GetMapping("/staff/purchases/current")
    @ResponseBody
    public ResponseEntity<ManualPurchaseService.Current> current(Authentication authentication) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(purchases.current(principal(authentication)));
    }

    @PostMapping("/staff/purchases")
    @ResponseBody
    public ResponseEntity<ManualPurchaseService.Confirmed> confirm(
            @RequestBody ConfirmRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (request == null) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(purchases.confirm(
                        principal(authentication),
                        request.authorizationId(),
                        request.amount(),
                        Boolean.TRUE.equals(request.confirmed()),
                        idempotencyKey));
    }

    @PostMapping("/staff/purchases/cancel")
    @ResponseBody
    public ResponseEntity<ManualPurchaseService.Confirmed> cancel(
            @RequestBody CancelRequest request, Authentication authentication) {
        if (request == null || request.authorizationId() == null) {
            throw DomainFailure.of(422, "VALIDATION_ERROR", "Request validation failed");
        }
        ManualPurchaseService.Confirmed committed = purchases.cancel(
                principal(authentication), request.authorizationId());
        ResponseEntity.BodyBuilder response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        return committed == null ? response.build() : response.body(committed);
    }

    private static StaffPrincipal principal(Authentication authentication) {
        if (authentication == null
                || !StaffBrowserCookies.CREDENTIALS.equals(authentication.getCredentials())
                || !(authentication.getPrincipal() instanceof StaffPrincipal principal)) {
            throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
        }
        return principal;
    }

    public record ConfirmRequest(UUID authorizationId, String amount, Boolean confirmed) {
    }

    public record CancelRequest(UUID authorizationId) {
    }
}
