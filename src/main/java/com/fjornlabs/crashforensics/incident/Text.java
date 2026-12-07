package com.fjornlabs.crashforensics.incident;

/**
 * Small text helpers: everything staff or clients type is cleaned before it is stored.
 */
public final class Text {
    private Text() {
    }

    /**
     * Normalizes line endings, drops control characters except newline and tab, trims, and cuts to max characters.
     */
    public static String note(String s, int max) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(Math.min(s.length(), max));
        for (int i = 0; i < s.length() && b.length() < max; i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
                c = '\n';
            }
            if (c == '\n' || c == '\t' || (c >= 0x20 && c != 0x7f)) b.append(c);
        }
        return b.toString().strip();
    }

    /**
     * A safe file-name-like label: letters, digits, dot, dash, underscore; at most 60 characters.
     */
    public static String label(String s, String fallback) {
        String t = s == null ? "" : s;
        int slash = Math.max(t.lastIndexOf('/'), t.lastIndexOf('\\'));
        if (slash >= 0) t = t.substring(slash + 1);
        t = t.replaceAll("[^A-Za-z0-9_.-]", "_").replaceAll("^[._-]+", "");
        if (t.length() > 60) t = t.substring(0, 60);
        return t.isEmpty() ? fallback : t;
    }

    /**
     * Keeps the last max characters (cut at a line start when possible). Logs are most interesting at the end.
     */
    public static String tail(String s, int max) {
        if (s.length() <= max) return s;
        String t = s.substring(s.length() - max);
        int nl = t.indexOf('\n');
        return nl >= 0 && nl < 4000 ? t.substring(nl + 1) : t;
    }
}
