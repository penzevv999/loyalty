package dev.loyalty.platform.customer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Controller
public class RecoveryController {

    private static final Logger log = LoggerFactory.getLogger(RecoveryController.class);

    private final CustomerSessionService sessions;
    private final CustomerUiProperties ui;
    private final CustomerCookies cookies;

    public RecoveryController(CustomerSessionService sessions, CustomerUiProperties ui, CustomerCookies cookies) {
        this.sessions = sessions;
        this.ui = ui;
        this.cookies = cookies;
    }

    @GetMapping("/recover")
    public ModelAndView form(CsrfToken csrf) {
        return page("customer/recover", null, csrf, HttpStatus.OK);
    }

    @PostMapping("/recover")
    public ModelAndView submit(
            @RequestParam(value = "code", required = false) String code,
            CsrfToken csrf,
            HttpServletRequest request,
            HttpServletResponse response) {
        try {
            CustomerSessionService.RecoveryResult result = sessions.recover(code, request.getRemoteAddr());
            if (!result.restored()) {
                return page("customer/recover", ui.getRecoveryFailed(), csrf, HttpStatus.BAD_REQUEST);
            }
            cookies.write(response, result.access().sessionToken(), result.access().deviceToken(), result.access().deviceExpiresAt());
            ModelAndView model = new ModelAndView("customer/issued");
            model.addObject("ui", ui);
            model.addObject("recoveryCode", result.access().recoveryCode());
            model.addObject("csrf", csrf);
            model.setStatus(HttpStatus.OK);
            return model;
        } catch (RuntimeException ex) {
            log.warn("Customer recovery failed");
            return page("customer/recover", ui.getError(), csrf, HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    private ModelAndView page(String view, String notice, CsrfToken csrf, HttpStatus status) {
        ModelAndView model = new ModelAndView(view);
        model.addObject("ui", ui);
        model.addObject("notice", notice);
        model.addObject("csrf", csrf);
        model.setStatus(status);
        return model;
    }
}
