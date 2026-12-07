package com.fjornlabs.crashforensics.core;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The ignored disconnect messages (config.json, detection.ignoredReasons) edited from the panel. Each entry is a regular
 * expression that must match the whole message, ignoring case. Only that one list is written back into config.json; every
 * other setting and note in the file stays as it is.
 */
public final class IgnoredReasons {
    public static final int MAX = 100, MAX_LEN = 200;
    private static final String[] PROBES = {"zq9 random text 4711", "Timed out", "Internal Exception: java.io.IOException: Connection reset"};

    private IgnoredReasons() {
    }

    /**
     * @return the cleaned pattern; throws IllegalArgumentException with a message for staff.
     */
    public static String check(String in) {
        String p = in == null ? "" : in.strip();
        if (p.isEmpty()) throw new IllegalArgumentException("Write the message (or a pattern) to ignore.");
        if (p.length() > MAX_LEN) throw new IllegalArgumentException("At most " + MAX_LEN + " characters.");
        if (p.contains("\n") || p.contains("\r"))
            throw new IllegalArgumentException("The pattern must be on one line.");
        Pattern c;
        try {
            c = Pattern.compile(p, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Not a valid pattern: " + e.getDescription() + ". To ignore an exact message, put a backslash before . ( ) [ ] * + ? | and $.");
        }
        if (SafeRegex.matches(c, PROBES[0]))
            throw new IllegalArgumentException("That would ignore every disconnect, so nothing would be recorded any more.");
        return p;
    }

    /**
     * True if the pattern also hides timeouts or network errors (allowed, but staff are warned).
     */
    public static boolean hidesErrors(String p) {
        Pattern c = Pattern.compile(p, Pattern.CASE_INSENSITIVE);
        return SafeRegex.matches(c, PROBES[1]) || SafeRegex.matches(c, PROBES[2]);
    }

    /**
     * A pattern that matches exactly this message (special characters escaped, numbers allowed to change).
     */
    public static String exact(String message) {
        String m = message == null ? "" : message.strip();
        StringBuilder b = new StringBuilder();
        for (char ch : m.toCharArray()) {
            if (Character.isDigit(ch)) {
                if (b.length() < 3 || !b.substring(b.length() - 3).equals("\\d+")) b.append("\\d+");
                continue;
            }
            if ("\\.[]{}()*+?^$|".indexOf(ch) >= 0) b.append('\\');
            b.append(ch);
        }
        return b.length() > MAX_LEN ? b.substring(0, MAX_LEN - 2) + ".*" : b.toString();
    }

    /**
     * Writes the list into config.json (detection.ignoredReasons).
     */
    public static synchronized void save(Path configFile, List<String> list) throws IOException {
        JsonObject root;
        if (Files.isRegularFile(configFile)) {
            if (Files.size(configFile) > 2_000_000) throw new IOException("config.json is too large");
            JsonElement e = JsonParser.parseString(Files.readString(configFile, StandardCharsets.UTF_8));
            if (!e.isJsonObject()) throw new IOException("config.json is not a JSON object");
            root = e.getAsJsonObject();
        } else root = new JsonObject();
        JsonArray a = new JsonArray();
        list.forEach(a::add);
        JsonObject det = root.get("detection") instanceof JsonObject d ? d : new JsonObject();
        det.add("ignoredReasons", a);
        root.add("detection", det);
        SuspectsRunner.writeAtomic(configFile, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n");
    }
}
