package dev.loyalty.platform.webcard;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.ModelAndView;

@Controller
public class WebCardController {

    private static final Logger log = LoggerFactory.getLogger(WebCardController.class);

    private final LoyaltyChannelProperties channels;
    private final CustomerCardAccess access;
    private final MemberCardReader reader;

    public WebCardController(
            LoyaltyChannelProperties channels, CustomerCardAccess access, MemberCardReader reader) {
        this.channels = channels;
        this.access = access;
        this.reader = reader;
    }

    @GetMapping("/card")
    public ModelAndView card() {
        if (!channels.getWeb().isEnabled()) {
            return page("card/off", HttpStatus.NOT_FOUND);
        }
        Optional<CustomerCardSubject> subject = access.current();
        if (subject.isEmpty()) {
            return page("card/closed", HttpStatus.FORBIDDEN);
        }
        try {
            ModelAndView model = new ModelAndView("card/loyalty-card", "card", reader.read(subject.get()));
            model.setStatus(HttpStatus.OK);
            return model;
        } catch (RuntimeException ex) {
            log.warn("Web card read failed");
            ModelAndView model = new ModelAndView("card/loyalty-card", "card", MemberCardView.error());
            model.setStatus(HttpStatus.OK);
            return model;
        }
    }

    private static ModelAndView page(String view, HttpStatus status) {
        ModelAndView model = new ModelAndView(view);
        model.setStatus(status);
        return model;
    }
}
