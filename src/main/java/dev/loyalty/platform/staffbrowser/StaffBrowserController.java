package dev.loyalty.platform.staffbrowser;

import java.util.UUID;

import dev.loyalty.platform.identity.application.StaffIdentityService;
import dev.loyalty.platform.identity.application.StaffPrincipal;
import dev.loyalty.platform.shared.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * HTML login, workplace, and logout. Passwords are read from the POST body only and are not
 * put back into the model, the redirect, or a log line. Every refusal uses the same text.
 */
@Controller
public class StaffBrowserController {

    private final StaffBrowserService browser;
    private final StaffBrowserCookies cookies;
    private final StaffIdentityService identity;
    private final StaffBrowserProperties properties;

    public StaffBrowserController(
            StaffBrowserService browser,
            StaffBrowserCookies cookies,
            StaffIdentityService identity,
            StaffBrowserProperties properties) {
        this.browser = browser;
        this.cookies = cookies;
        this.identity = identity;
        this.properties = properties;
    }

    @GetMapping("/staff/login")
    public ModelAndView form(
            @RequestParam(name = "expired", required = false) String expired,
            Authentication authentication,
            CsrfToken csrf) {
        if (authentication != null && authentication.getPrincipal() instanceof StaffPrincipal) {
            return new ModelAndView("redirect:/staff/workspace");
        }
        return login(null, "1".equals(expired), csrf, HttpStatus.OK);
    }

    @PostMapping("/staff/login")
    public ModelAndView login(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam(name = "username", required = false) String username,
            @RequestParam(name = "password", required = false) String password,
            CsrfToken csrf) {
        if (request.getQueryString() != null) {
            return login(properties.getUi().getFailure(), false, csrf, HttpStatus.UNAUTHORIZED);
        }
        try {
            StaffIdentityService.IssuedSession session = browser.login(username, password);
            cookies.supersede(request, response, session);
            return new ModelAndView("redirect:/staff/workspace");
        } catch (DomainFailure ex) {
            return login(properties.getUi().getFailure(), false, csrf, HttpStatus.UNAUTHORIZED);
        }
    }

    @GetMapping("/staff/workspace")
    public ModelAndView workspace(Authentication authentication, CsrfToken csrf) {
        ModelAndView model = new ModelAndView("staff/workspace");
        model.addObject("ui", properties.getUi());
        model.addObject("workspace", browser.workspace(principal(authentication)));
        model.addObject("csrf", csrf);
        return model;
    }

    @PostMapping("/staff/workspace/location")
    public ModelAndView choose(
            Authentication authentication,
            @RequestParam(name = "locationId", required = false) UUID locationId,
            CsrfToken csrf) {
        try {
            browser.selectLocation(principal(authentication), locationId);
        } catch (DomainFailure ex) {
            ModelAndView model = workspace(authentication, csrf);
            model.setStatus(HttpStatus.FORBIDDEN);
            model.addObject("failure", properties.getUi().getLocationDenied());
            return model;
        }
        return new ModelAndView("redirect:/staff/workspace");
    }

    @PostMapping("/staff/logout")
    public ModelAndView logout(HttpServletRequest request, HttpServletResponse response) {
        String token = cookies.read(request);
        if (token != null) {
            try {
                identity.logout(token);
            } catch (DomainFailure ignored) {
                // Already revoked. The cookie is still cleared.
            }
        }
        cookies.clear(response);
        return new ModelAndView("redirect:/staff/login");
    }

    private ModelAndView login(String failure, boolean ended, CsrfToken csrf, HttpStatus status) {
        ModelAndView model = new ModelAndView("staff/login");
        model.setStatus(status);
        model.addObject("ui", properties.getUi());
        model.addObject("failure", failure);
        model.addObject("ended", ended);
        model.addObject("csrf", csrf);
        return model;
    }

    private static StaffPrincipal principal(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof StaffPrincipal staff) {
            return staff;
        }
        throw DomainFailure.of(401, "UNAUTHENTICATED", "Authentication is required");
    }
}
