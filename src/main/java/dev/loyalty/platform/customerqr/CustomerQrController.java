package dev.loyalty.platform.customerqr;

import dev.loyalty.platform.customer.CustomerCookies;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * Creates a QR image for the customer session cookie. The opaque secret is not
 * written to a URL, a log line, or the JSON error body. The response is the PNG only.
 * {@code X-QR-Expires-At} and {@code X-QR-Server-Time} are the effective expiry
 * and the server clock used to compute it. {@code X-QR-Refresh-After-Seconds}
 * is zero when the customer session, not the configured TTL, bounds the code.
 */
@Controller
public class CustomerQrController {

    private final CustomerQrService qr;
    private final CustomerCookies cookies;

    public CustomerQrController(CustomerQrService qr, CustomerCookies cookies) {
        this.qr = qr;
        this.cookies = cookies;
    }

    @PostMapping(path = "/card/qr", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> issue(HttpServletRequest request) {
        CustomerQrService.IssuedQr issued = qr.issue(CustomerCookies.read(request, cookies.sessionName()));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .header("X-QR-Expires-At", issued.expiresAt().toString())
                .header("X-QR-Server-Time", issued.serverTime().toString())
                .header("X-QR-Ttl-Seconds", Long.toString(issued.ttlSeconds()))
                .header("X-QR-Refresh-After-Seconds", Long.toString(issued.refreshAfterSeconds()))
                .contentType(MediaType.IMAGE_PNG)
                .body(issued.png());
    }
}
