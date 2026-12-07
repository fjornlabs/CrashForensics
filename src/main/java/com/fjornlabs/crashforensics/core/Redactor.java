package com.fjornlabs.crashforensics.core;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Sanitizes text before it is written to disk (and later shown in a panel or sent to Discord).
 */
public final class Redactor {
    // An IPv4 address (octets 0-255, optional port). Four-part version numbers look the same, so skip them by context:
    // after '@' (java.base@21.0.13.1), after "version " / "Version: ", or followed by '+', '-' or more dotted digits.
    private static final String OCT = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile("/?(?<![\\w.@+-])(?<![Vv]ersion: )(?<![Vv]ersion )(?:" + OCT + "\\.){3}" + OCT + "(?::\\d{1,5})?(?![\\w+-]|\\.\\d)");
    // Full form (4+ groups) and "::" compressed form. Plain times like 17:05:11 have too few groups to match.
    private static final Pattern IPV6_FULL = Pattern.compile("\\b(?:[0-9a-fA-F]{1,4}:){4,7}[0-9a-fA-F]{1,4}\\b");
    private static final Pattern IPV6_COMPRESSED =
            Pattern.compile("(?<![\\w:])(?:[0-9a-fA-F]{1,4}:){1,6}:(?:[0-9a-fA-F]{1,4})?(?![\\w:])");
    private static final Pattern UNIX_HOME = Pattern.compile("(/home/|/Users/)[^/\\s]+");
    private static final Pattern WIN_HOME = Pattern.compile("([A-Za-z]:\\\\Users\\\\)[^\\\\\\s]+");

    private Redactor() {
    }

    /**
     * One line, no control characters, IPs and home-directory user names removed, length-capped.
     */
    public static String clean(String s, int maxLen) {
        if (s == null) return "";
        String t = s.replaceAll("\\p{Cc}", " ");
        t = IPV4.matcher(t).replaceAll("<ip>");
        t = IPV6_FULL.matcher(t).replaceAll("<ip>");
        t = IPV6_COMPRESSED.matcher(t).replaceAll("<ip>");
        t = UNIX_HOME.matcher(t).replaceAll("$1<user>");
        t = WIN_HOME.matcher(t).replaceAll("$1<user>");
        t = t.strip();
        if (t.length() > maxLen) t = t.substring(0, Math.max(0, maxLen - 1)) + "…";
        return t;
    }

    /**
     * "Outer: msg <- Cause: msg <- ..." with a depth and length cap. Never throws.
     */
    public static String describe(Throwable th, int maxDepth, int maxLen) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable t = th;
        int depth = 0;
        while (t != null && depth < maxDepth && seen.add(t)) {
            if (depth > 0) sb.append(" <- ");
            sb.append(t.getClass().getSimpleName());
            String m;
            try {
                m = t.getMessage();
            } catch (RuntimeException e) {
                m = "(message unavailable)";
            }
            if (m != null) sb.append(": ").append(m);
            t = t.getCause();
            depth++;
        }
        return clean(sb.toString(), maxLen);
    }
}
