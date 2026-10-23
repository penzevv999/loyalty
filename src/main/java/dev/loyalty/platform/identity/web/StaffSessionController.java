package dev.loyalty.platform.identity.web;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/staff/sessions/current")
public class StaffSessionController {

    private final StaffIdentityService identity;

    public StaffSessionController(StaffIdentityService identity) {
        this.identity = identity;
    }

    @DeleteMapping
    ResponseEntity<Void> logout(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        String token = header == null ? "" : header.substring("Bearer ".length()).trim();
        identity.logout(token);
        return ResponseEntity.noContent().build();
    }
}
