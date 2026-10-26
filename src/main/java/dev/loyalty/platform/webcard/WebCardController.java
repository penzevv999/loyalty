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
    private final WebCardUiProperties ui;
    private final WebCardTexts texts;

    public WebCardController(
            LoyaltyChannelProperties channels,
            CustomerCardAccess access,
            MemberCardReader reader,
            WebCardUiProperties ui) {
        this.channels = channels;
        this.access = access;
        this.reader = reader;
        this.ui = ui;
        this.texts = new WebCardTexts(ui);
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
            return card(reader.read(subject.get()), HttpStatus.OK);
        } catch (RuntimeException ex) {
            log.warn("Web card read failed");
            return card(MemberCardView.error(texts.error()), HttpStatus.OK);
        }
    }

    private ModelAndView card(MemberCardView view, HttpStatus status) {
        ModelAndView model = new ModelAndView("card/loyalty-card", "card", view);
        model.addObject("ui", ui);
        model.setStatus(status);
        return model;
    }

    private ModelAndView page(String view, HttpStatus status) {
        ModelAndView model = new ModelAndView(view);
        model.addObject("ui", ui);
        model.setStatus(status);
        return model;
    }
}
