package com.fjornlabs.crashforensics.incident;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * URL checks. A link is only ever shown or fetched after it passes.
 */
public final class UrlCheck {
    public static final int MAX_URL = 500;

    private UrlCheck() {
    }

    /**
     * @return the trimmed URL if it is a plain http or https link (printable ASCII, a dotted host or IP literal, no user:password), else null. Used for links the server may fetch.
     */
    public static String webUrl(String raw) {
        if (raw == null) return null;
        String u = raw.strip();
        if (u.isEmpty() || u.length() > 1000) return null;
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return null;
        }
        try {
            URI uri = new URI(u);
            String s = uri.getScheme();
            if (!"https".equalsIgnoreCase(s) && !"http".equalsIgnoreCase(s)) return null;
            String h = uri.getHost();
            if (h == null || (h.indexOf('.') < 0 && h.indexOf(':') < 0)) return null;
            if (uri.getRawUserInfo() != null) return null;
            return u;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * @return the trimmed URL if it is a plain https link (printable ASCII, a dotted host, no user:password), else null
     */
    public static String httpsUrl(String raw) {
        if (raw == null) return null;
        String u = raw.strip();
        if (u.isEmpty() || u.length() > MAX_URL) return null;
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return null;
        }
        try {
            URI uri = new URI(u);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return null;
            String h = uri.getHost();
            if (h == null || h.indexOf('.') < 0) return null;
            if (uri.getRawUserInfo() != null) return null;
            return u;
        } catch (URISyntaxException e) {
            return null;
        }
    }
}
