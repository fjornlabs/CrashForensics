package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What staff did and where: status and severity changes, fixes, notes, deletions, settings, rules, Discord buttons and
 * in-game commands. One JSON line per action in crash-forensics/audit.jsonl ({t, by, via, action, target, detail}); the
 * newest 5000 are kept in memory for the panel and the file is cut back to them when it grows past 2 MB. Thread-safe.
 */
public final class AuditLog {
    public record Entry(long t, String by, String via, String action, String target, String detail) {
    }

    private static final int KEEP = 5000;
    private static volatile AuditLog current;

    /** The running server's log (set at start, cleared at stop). */
    public static void use(AuditLog log) {
        current = log;
    }

    public static AuditLog current() {
        return current;
    }

    /**
     * Records on the running server's log; does nothing when none is running. via: "panel", "discord" or "game".
     */
    public static void note(String by, String via, String action, String target, String detail) {
        AuditLog a = current;
        if (a != null) a.record(by, via, action, target, detail);
    }

    private static final long MAX_FILE = 2_000_000;
    private final Path file;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();

    public AuditLog(Path file) {
        this.file = file;
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 20_000_000)
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    try {
                        JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                        add(new Entry(o.get("t").getAsLong(), str(o, "by"), str(o, "via"), str(o, "action"), str(o, "target"), str(o, "detail")));
                    } catch (RuntimeException ignored) {
                        // a broken line (cut off by a crash): skip it
                    }
                }
        } catch (IOException ignored) {
        }
    }

    /**
     * Records one action. via: "panel", "discord" or "game". Never throws.
     */
    public void record(String by, String via, String action, String target, String detail) {
        Entry e = new Entry(System.currentTimeMillis(), clip(by, 40), clip(via, 10), clip(action, 40), clip(target, 120), clip(detail, 300));
        JsonObject o = json(e);
        synchronized (this) {
            add(e);
            try {
                Files.writeString(file, o + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if (Files.size(file) > MAX_FILE) rewrite();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * The newest entries first, at most limit, optionally only those whose text contains q.
     */
    public synchronized JsonObject json(int limit, String q) {
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        JsonArray a = new JsonArray();
        var it = entries.descendingIterator();
        while (it.hasNext() && a.size() < limit) {
            Entry e = it.next();
            if (!needle.isEmpty() && !(e.by() + " " + e.via() + " " + e.action() + " " + e.target() + " " + e.detail()).toLowerCase(Locale.ROOT).contains(needle))
                continue;
            a.add(json(e));
        }
        JsonObject o = new JsonObject();
        o.add("entries", a);
        o.addProperty("total", entries.size());
        return o;
    }

    private void add(Entry e) {
        entries.addLast(e);
        while (entries.size() > KEEP) entries.removeFirst();
    }

    private void rewrite() throws IOException {
        List<String> lines = new ArrayList<>();
        for (Entry e : entries) lines.add(json(e).toString());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, lines, StandardCharsets.UTF_8);
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static JsonObject json(Entry e) {
        JsonObject o = new JsonObject();
        o.addProperty("t", e.t());
        o.addProperty("by", e.by());
        o.addProperty("via", e.via());
        o.addProperty("action", e.action());
        if (!e.target().isEmpty()) o.addProperty("target", e.target());
        if (!e.detail().isEmpty()) o.addProperty("detail", e.detail());
        return o;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ').strip();
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
