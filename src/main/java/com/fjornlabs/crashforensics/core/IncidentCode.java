package com.fjornlabs.crashforensics.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The incident ID players can give staff, e.g. "CF-7K3Q9A": six characters from a checksum of the incident's name, in
 * Crockford base 32 (no I, L, O or U, so it is easy to read out and type). Always the same for the same incident.
 */
public final class IncidentCode {
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    /**
     * "CF-7K3Q9A", "cf 7k3q9a", "CF7K3Q9A"; also with the letters people mistype (O for 0, I or L for 1).
     */
    private static final Pattern IN_TEXT = Pattern.compile("(?i)(?<![A-Z0-9])CF[-_ ]?([0-9A-Z]{6})(?![A-Z0-9])");
    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();

    private IncidentCode() {
    }

    public static String of(String incidentId) {
        if (incidentId == null) return "";
        String c = CACHE.get(incidentId);
        if (c != null) return c;
        byte[] h;
        try {
            h = MessageDigest.getInstance("SHA-256").digest(incidentId.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long bits = ((h[0] & 0xFFL) << 24) | ((h[1] & 0xFFL) << 16) | ((h[2] & 0xFFL) << 8) | (h[3] & 0xFFL);
        StringBuilder b = new StringBuilder("CF-");
        for (int i = 5; i >= 0; i--) b.append(ALPHABET[(int) ((bits >> (i * 5)) & 31)]);
        c = b.toString();
        if (CACHE.size() > 20_000) CACHE.clear();
        CACHE.put(incidentId, c);
        return c;
    }

    /**
     * The codes in a text (at most `max`, each once), normalised to "CF-XXXXXX".
     */
    public static List<String> find(String text, int max) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (text == null) return new ArrayList<>();
        Matcher m = IN_TEXT.matcher(text.length() > 8000 ? text.substring(0, 8000) : text);
        while (m.find() && out.size() < max) {
            String n = normalise(m.group(1));
            if (n != null) out.add("CF-" + n);
        }
        return new ArrayList<>(out);
    }

    /**
     * One typed code ("cf-7k3q9a", "7K3Q9A") to "CF-7K3Q9A", or null.
     */
    public static String parse(String typed) {
        if (typed == null) return null;
        String t = typed.strip().toUpperCase(Locale.ROOT).replaceFirst("^CF[-_ ]?", "");
        if (t.length() != 6) return null;
        String n = normalise(t);
        return n == null ? null : "CF-" + n;
    }

    private static String normalise(String six) {
        StringBuilder b = new StringBuilder();
        for (char ch : six.toUpperCase(Locale.ROOT).toCharArray()) {
            char c = switch (ch) {
                case 'O' -> '0';
                case 'I', 'L' -> '1';
                default -> ch;
            };
            if (c == 'U' || new String(ALPHABET).indexOf(c) < 0) return null;
            b.append(c);
        }
        return b.toString();
    }
}
