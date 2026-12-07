package com.fjornlabs.crashforensics.log;

import com.fjornlabs.crashforensics.core.DisconnectFeed;
import com.fjornlabs.crashforensics.core.LogWatch;
import com.fjornlabs.crashforensics.core.Redactor;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Log4j2 appender attached to the root logger. It never blocks and never throws: it checks the
 * logger name first, then hands plain strings to {@link DisconnectFeed}. It does not assume which
 * thread the event was logged on.
 */
public final class DisconnectAppender extends AbstractAppender {
    private static final String NAME = "CrashForensicsAppender";

    private final DisconnectFeed feed;
    /**
     * Every WARN and ERROR line also goes here (the continuous log watch); null = off.
     */
    public volatile LogWatch logWatch;

    private DisconnectAppender(DisconnectFeed feed) {
        super(NAME, null, null, true, Property.EMPTY_ARRAY);
        this.feed = feed;
    }

    @Override
    public void append(LogEvent event) {
        try {
            String logger = event.getLoggerName();
            var lw = logWatch;
            if (lw != null && event.getLevel().isMoreSpecificThan(Level.WARN)) {
                Throwable th = event.getThrown();
                lw.offer(logger, event.getLevel().name(), event.getThreadName(), event.getMessage().getFormattedMessage(), th == null ? null : stack(th), event.getTimeMillis());
            }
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

    /**
     * The exception like the log prints it, short: each cause with up to 8 frames, at most 4 causes, redacted.
     */
    static String stack(Throwable th) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable t = th;
        int depth = 0;
        while (t != null && depth < 4 && seen.add(t)) {
            String m;
            try {
                m = t.getMessage();
            } catch (RuntimeException e) {
                m = null;
            }
            sb.append(depth == 0 ? "" : "Caused by: ").append(t.getClass().getName()).append(m == null ? "" : ": " + m).append('\n');
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(8, st.length); i++) sb.append("\tat ").append(st[i]).append('\n');
            if (st.length > 8) sb.append("\t... ").append(st.length - 8).append(" more\n");
            t = t.getCause();
            depth++;
        }
        String s = sb.toString();
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) out.append(Redactor.clean(line, 300)).append('\n');
        return out.length() > 4000 ? out.substring(0, 4000) : out.toString().stripTrailing();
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
