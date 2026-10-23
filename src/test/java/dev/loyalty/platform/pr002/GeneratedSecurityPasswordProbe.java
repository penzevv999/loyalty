package dev.loyalty.platform.pr002;

import java.util.concurrent.atomic.AtomicBoolean;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

public class GeneratedSecurityPasswordProbe extends AppenderBase<ILoggingEvent> {

    static final AtomicBoolean SEEN = new AtomicBoolean(false);

    @Override
    protected void append(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        if (message != null && message.contains("Using generated security password")) {
            SEEN.set(true);
        }
    }
}
