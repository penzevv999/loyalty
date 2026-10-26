package dev.loyalty.platform.customer;

import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Controller
public class SessionController {

    private final CustomerSessionService sessions;
    private final CustomerCookies cookies;
    private final CustomerUiProperties ui;

    public SessionController(CustomerSessionService sessions, CustomerCookies cookies, CustomerUiProperties ui) {
        this.sessions = sessions;
        this.cookies = cookies;
        this.ui = ui;
    }

    @PostMapping("/session/refresh")
    public ModelAndView refresh(CsrfToken csrf, HttpServletRequest request, HttpServletResponse response) {
        CustomerSessionService.OpenResult result = sessions.open(
                CustomerCookies.read(request, cookies.sessionName()),
                CustomerCookies.read(request, cookies.deviceName()),
                true);
        if (result.kind() != CustomerSessionService.OpenResult.Kind.OPEN) {
            ModelAndView model = new ModelAndView("customer/message");
            model.addObject("ui", ui);
            model.addObject("title", ui.getUnavailableTitle());
            model.addObject("text", ui.getUnavailable());
            model.addObject("csrf", csrf);
            model.setStatus(HttpStatus.FORBIDDEN);
            return model;
        }
        cookies.write(response, result.sessionToken(), result.deviceToken(), result.deviceExpiresAt());
        RedirectView redirect = new RedirectView("/card");
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        redirect.setExposeModelAttributes(false);
        return new ModelAndView(redirect);
    }

    @PostMapping("/session/logout")
    public ModelAndView logout(HttpServletRequest request, HttpServletResponse response) {
        sessions.logout(
                CustomerCookies.read(request, cookies.sessionName()),
                CustomerCookies.read(request, cookies.deviceName()));
        cookies.clear(response);
        RedirectView redirect = new RedirectView("/card");
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        redirect.setExposeModelAttributes(false);
        return new ModelAndView(redirect);
    }
}
