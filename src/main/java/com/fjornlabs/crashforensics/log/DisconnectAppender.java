package com.fjornlabs.crashforensics.log;

import com.fjornlabs.crashforensics.core.DisconnectFeed;
import com.fjornlabs.crashforensics.core.Redactor;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;

/**
 * Log4j2 appender attached to the root logger. It never blocks and never throws: it checks the
 * logger name first, then hands plain strings to {@link DisconnectFeed}. It does not assume which
 * thread the event was logged on.
 */
public final class DisconnectAppender extends AbstractAppender {
    private static final String NAME = "CrashForensicsAppender";

    private final DisconnectFeed feed;

    private DisconnectAppender(DisconnectFeed feed) {
        super(NAME, null, null, true, Property.EMPTY_ARRAY);
        this.feed = feed;
    }

    @Override
    public void append(LogEvent event) {
        try {
            String logger = event.getLoggerName();
            if (!feed.interested(logger)) {
                feed.eventsSeen.incrementAndGet();
                return;
            }
            Throwable t = event.getThrown();
            feed.onLogEvent(
                    logger,
                    event.getLevel().name(),
                    event.getMessage().getFormattedMessage(),
                    t == null ? null : Redactor.describe(t, 4, 400),
                    event.getTimeMillis());
        } catch (RuntimeException ignored) {
            // a logging hook must never break logging
        }
    }

    public static DisconnectAppender install(DisconnectFeed feed) {
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        Configuration cfg = ctx.getConfiguration();
        DisconnectAppender a = new DisconnectAppender(feed);
        a.start();
        cfg.addAppender(a);
        cfg.getRootLogger().addAppender(a, null, null);
        ctx.updateLoggers();
        return a;
    }

    public void uninstall() {
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        ctx.getConfiguration().getRootLogger().removeAppender(NAME);
        ctx.updateLoggers();
        stop();
    }
}
