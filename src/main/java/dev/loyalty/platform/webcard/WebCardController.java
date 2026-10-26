package dev.loyalty.platform.webcard;

import java.util.Optional;

import dev.loyalty.platform.customer.CustomerCookies;
import dev.loyalty.platform.customer.CustomerProperties;
import dev.loyalty.platform.customer.CustomerUiProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.ModelAndView;

@Controller
public class WebCardController {

    private static final Logger log = LoggerFactory.getLogger(WebCardController.class);

    private final LoyaltyChannelProperties channels;
    private final CustomerCardAccess access;
    private final MemberCardReader reader;
    private final WebCardUiProperties ui;
    private final CustomerUiProperties customerUi;
    private final CustomerProperties customers;
    private final WebCardTexts texts;

    public WebCardController(
            LoyaltyChannelProperties channels,
            CustomerCardAccess access,
            MemberCardReader reader,
            WebCardUiProperties ui,
            CustomerUiProperties customerUi,
            CustomerProperties customers) {
        this.channels = channels;
        this.access = access;
        this.reader = reader;
        this.ui = ui;
        this.customerUi = customerUi;
        this.customers = customers;
        this.texts = new WebCardTexts(ui);
    }

    @GetMapping("/card")
    public ModelAndView card(CsrfToken csrf, HttpServletRequest request) {
        if (!channels.getWeb().isEnabled()) {
            return page("card/off", HttpStatus.NOT_FOUND, csrf);
        }
        Optional<CustomerCardSubject> subject = access.current();
        if (subject.isEmpty()) {
            if (Boolean.TRUE.equals(request.getAttribute(CustomerCookies.CONTINUE))) {
                return page("customer/continue", HttpStatus.FORBIDDEN, csrf);
            }
            return page("card/closed", HttpStatus.FORBIDDEN, csrf);
        }
        try {
            return card(reader.read(subject.get()), HttpStatus.OK, csrf);
        } catch (RuntimeException ex) {
            log.warn("Web card read failed");
            return card(MemberCardView.error(texts.error()), HttpStatus.OK, csrf);
        }
    }

    private ModelAndView card(MemberCardView view, HttpStatus status, CsrfToken csrf) {
        ModelAndView model = new ModelAndView("card/loyalty-card", "card", view);
        model.addObject("ui", ui);
        model.addObject("customerUi", customerUi);
        model.addObject("csrf", csrf);
        model.addObject("qrEnabled", customers.getQr().isEnabled());
        model.addObject("qrEligible", "ready".equals(view.phase()) || "incomplete".equals(view.phase()) || "error".equals(view.phase()));
        model.setStatus(status);
        return model;
    }

    private ModelAndView page(String view, HttpStatus status, CsrfToken csrf) {
        ModelAndView model = new ModelAndView(view);
        model.addObject("ui", ui);
        model.addObject("customerUi", customerUi);
        model.addObject("csrf", csrf);
        model.setStatus(status);
        return model;
    }
}
