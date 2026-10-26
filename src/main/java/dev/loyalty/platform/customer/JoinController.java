package dev.loyalty.platform.customer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

import jakarta.servlet.http.HttpServletResponse;

@Controller
public class JoinController {

    private static final Logger log = LoggerFactory.getLogger(JoinController.class);

    private final CustomerRegistrationService registration;
    private final CustomerUiProperties ui;
    private final CustomerCookies cookies;

    public JoinController(CustomerRegistrationService registration, CustomerUiProperties ui, CustomerCookies cookies) {
        this.registration = registration;
        this.ui = ui;
        this.cookies = cookies;
    }

    @GetMapping("/join/{code}")
    public ModelAndView form(@PathVariable String code, CsrfToken csrf) {
        return registration.cafeName(code)
                .map(cafe -> join(code, cafe, null, csrf, HttpStatus.OK))
                .orElseGet(() -> message(ui.getUnavailableTitle(), ui.getUnavailable(), HttpStatus.NOT_FOUND, csrf));
    }

    @PostMapping("/join/{code}")
    public ModelAndView submit(
            @PathVariable String code,
            @RequestParam(value = "phone", required = false) String phone,
            @RequestParam(value = "accepted", required = false) String accepted,
            CsrfToken csrf,
            HttpServletResponse response) {
        try {
            CustomerRegistrationService.RegistrationResult result =
                    registration.register(code, phone, "true".equals(accepted));
            return switch (result.kind()) {
                case CREATED -> {
                    cookies.write(response, result.access().sessionToken(), result.access().deviceToken(), result.access().deviceExpiresAt());
                    yield issued(result.access().recoveryCode(), csrf);
                }
                case PHONE -> join(code, registration.cafeName(code).orElse(""), ui.getInvalidPhone(), csrf, HttpStatus.BAD_REQUEST);
                case CONSENT -> join(code, registration.cafeName(code).orElse(""), ui.getConsentRequired(), csrf, HttpStatus.BAD_REQUEST);
                case OTP -> message(ui.getUnavailableTitle(), ui.getUnavailable(), HttpStatus.FORBIDDEN, csrf);
                case CLOSED -> message(ui.getUnavailableTitle(), ui.getUnavailable(), HttpStatus.NOT_FOUND, csrf);
            };
        } catch (RuntimeException ex) {
            log.warn("Customer registration failed");
            return message(ui.getUnavailableTitle(), ui.getError(), HttpStatus.INTERNAL_SERVER_ERROR, csrf);
        }
    }

    private ModelAndView join(String code, String cafe, String notice, CsrfToken csrf, HttpStatus status) {
        ModelAndView model = new ModelAndView("customer/join");
        model.addObject("ui", ui);
        model.addObject("code", code);
        model.addObject("cafe", cafe);
        model.addObject("notice", notice);
        model.addObject("csrf", csrf);
        model.setStatus(status);
        return model;
    }

    private ModelAndView issued(String recoveryCode, CsrfToken csrf) {
        ModelAndView model = new ModelAndView("customer/issued");
        model.addObject("ui", ui);
        model.addObject("recoveryCode", recoveryCode);
        model.addObject("csrf", csrf);
        model.setStatus(HttpStatus.OK);
        return model;
    }

    private ModelAndView message(String title, String text, HttpStatus status, CsrfToken csrf) {
        ModelAndView model = new ModelAndView("customer/message");
        model.addObject("ui", ui);
        model.addObject("title", title);
        model.addObject("text", text);
        model.addObject("csrf", csrf);
        model.setStatus(status);
        return model;
    }
}
