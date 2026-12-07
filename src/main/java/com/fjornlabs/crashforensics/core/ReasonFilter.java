package com.fjornlabs.crashforensics.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Decides whether a disconnect reason is an incident, and of what kind.
 */
public final class ReasonFilter {
    public enum Category {
        /**
         * Includes "Disconnected" with no connection error nearby. ABRUPT is decided later, in DisconnectFeed.
         */
        IGNORED, TIMEOUT, EXCEPTION, OTHER,
        /**
         * Logged as "Disconnected" but a connection error (e.g. Connection reset by peer) was logged moments before.
         */
        ABRUPT;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final List<Pattern> ignored = new ArrayList<>();
    private final List<String> sources = new ArrayList<>();

    public ReasonFilter(List<String> patterns, Consumer<String> warn) {
        for (String p : patterns) {
            try {
                ignored.add(Pattern.compile(p, Pattern.CASE_INSENSITIVE));
                sources.add(p);
            } catch (PatternSyntaxException e) {
                warn.accept("ignoring bad ignoredReasons entry '" + p + "': " + e.getDescription());
            }
        }
    }

    /**
     * The ignored-reasons entry that matches this message, or null.
     */
    public String matchingPattern(String reason) {
        String r = reason == null ? "" : reason;
        for (int i = 0; i < ignored.size(); i++) if (SafeRegex.matches(ignored.get(i), r)) return sources.get(i);
        return null;
    }

    public Category classify(String reason) {
        String r = reason == null ? "" : reason;
        for (Pattern p : ignored) {
            if (SafeRegex.matches(p, r)) return Category.IGNORED;
        }
        if (r.startsWith("Timed out")) return Category.TIMEOUT;
        if (r.startsWith("Internal Exception")) return Category.EXCEPTION;
        return Category.OTHER;
    }
}
