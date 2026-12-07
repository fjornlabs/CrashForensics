package com.fjornlabs.crashforensics.core;

import com.fjornlabs.crashforensics.analyzer.Analyzer;
import com.fjornlabs.crashforensics.analyzer.Finding;
import com.fjornlabs.crashforensics.analyzer.Report;
import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The server log as it is written, not only after a crash: every WARN and ERROR line (with its exception) is collected
 * by the log hook, and once a minute grouped and checked. Lines that differ only in numbers, ids or coordinates count as
 * one problem ("Can't keep up! ... 2041ms" and "... 3120ms" are the same). Each new problem is run through the analyzer
 * rules once, so a known cause shows its title and advice. Kept in crash-forensics/log-watch.json (at most 300
 * problems; quiet ones are forgotten after 7 days). Staff can mute a problem (no Discord, listed last) or delete it.
 * <p>offer() is called on any logging thread and never blocks; everything else runs on the writer thread.
 */
public final class LogWatch {
    /**
     * A problem worth a Discord post: new, not muted, and matching a high/critical rule or repeating a lot.
     */
    public record Post(String key, String level, String logger, String message, String ruleTitle, String severity,
                       String action, int lastHour, long firstMs) {
    }

    private record Line(long t, String level, String logger, String thread, String message, String stack) {
    }

    private static final int MAX_QUEUE = 2000, MAX_ENTRIES = 300, MAX_NEW_CHECKS = 40;
    private static final long BUCKET_MS = 600_000L;
    private static final long KEEP_QUIET_MS = 7L * 86_400_000L;
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern HEX = Pattern.compile("\\b(?:0x)?[0-9a-fA-F]{6,}\\b");
    private static final Pattern NUM = Pattern.compile("-?\\d+(?:[.,]\\d+)?");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final Path file;
    private final Consumer<String> warn;
    private final ConcurrentLinkedQueue<Line> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();
    private final Map<String, JsonObject> entries = new LinkedHashMap<>();   // key -> entry; writer thread (and json() under lock)

    public LogWatch(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    /**
     * Any thread, never blocks. Only WARN and worse; our own lines are skipped (no loops).
     */
    public void offer(String logger, String level, String thread, String message, String stack, long timeMs) {
        if (!(level.equals("WARN") || level.equals("ERROR") || level.equals("FATAL"))) return;
        if (logger != null && logger.startsWith("com.fjornlabs.crashforensics")) return;
        if (queued.incrementAndGet() > MAX_QUEUE) {
            queued.decrementAndGet();
            dropped.incrementAndGet();
            return;
        }
        queue.add(new Line(timeMs, level, logger == null ? "" : logger, thread == null ? "" : thread, message == null ? "" : message, stack));
    }

    /**
     * The grouping key: level, logger and the message with numbers, ids and hex values blanked out.
     */
    static String key(String level, String logger, String message) {
        String m = message.length() > 300 ? message.substring(0, 300) : message;
        m = UUID.matcher(m).replaceAll("<id>");
        m = HEX.matcher(m).replaceAll("<hex>");
        m = NUM.matcher(m).replaceAll("#");
        m = m.replaceAll("\\s+", " ").strip();
        return level + "|" + shortLogger(logger) + "|" + m;
    }

    private static String shortLogger(String logger) {
        int i = logger.lastIndexOf('.');
        return i >= 0 && i < logger.length() - 1 ? logger.substring(i + 1) : logger;
    }

    /**
     * Writer thread, once a minute: groups the new lines, checks new problems against the rules (analyzer may be null),
     * forgets old quiet ones, saves. Returns the problems to post to Discord now (marked as posted).
     */
    public List<Post> drain(Analyzer analyzer, long now, boolean wantPosts) {
        List<Line> lines = new ArrayList<>();
        for (Line l; (l = queue.poll()) != null; ) {
            queued.decrementAndGet();
            lines.add(l);
        }
        List<String> fresh = new ArrayList<>();
        synchronized (this) {
            for (Line l : lines) {
                String msg = Redactor.clean(l.message, 500);
                String k = key(l.level, l.logger, msg);
                JsonObject e = entries.get(k);
                if (e == null) {
                    if (entries.size() >= MAX_ENTRIES) evictOne();
                    e = new JsonObject();
                    e.addProperty("key", k);
                    e.addProperty("level", l.level);
                    e.addProperty("logger", Redactor.clean(l.logger, 120));
                    e.addProperty("thread", Redactor.clean(l.thread, 60));
                    e.addProperty("firstMs", l.t);
                    e.addProperty("count", 0);
                    e.add("hours", new JsonArray());
                    entries.put(k, e);
                    fresh.add(k);
                }
                e.addProperty("message", msg);
                if (l.stack != null && !l.stack.isEmpty()) e.addProperty("stack", l.stack);
                e.addProperty("lastMs", l.t);
                e.addProperty("count", e.get("count").getAsLong() + 1);
                bump(e, l.t);
            }
            // rules: each new problem once (bounded per minute; the rest is checked next minute)
            if (analyzer != null) {
                int checks = 0;
                for (JsonObject e : entries.values()) {
                    if (e.has("checked")) continue;
                    if (checks++ >= MAX_NEW_CHECKS) break;
                    check(analyzer, e);
                }
            }
            entries.values().removeIf(e -> now - e.get("lastMs").getAsLong() > KEEP_QUIET_MS);
        }
        List<Post> posts = new ArrayList<>();
        if (wantPosts) synchronized (this) {
            for (JsonObject e : entries.values()) {
                if (e.has("posted") || e.has("mutedAtMs")) continue;
                int hour = lastHour(e, now);
                String sev = e.has("severity") ? e.get("severity").getAsString() : "";
                boolean byRule = (sev.equals("critical") || sev.equals("error")) && e.has("ruleTitle");
                boolean byCount = e.get("level").getAsString().matches("ERROR|FATAL") && hour >= 20;
                if (!byRule && !byCount) continue;
                e.addProperty("posted", now);
                posts.add(new Post(e.get("key").getAsString(), e.get("level").getAsString(), e.get("logger").getAsString(), e.get("message").getAsString(),
                        str(e, "ruleTitle"), sev, str(e, "action"), hour, e.get("firstMs").getAsLong()));
            }
        }
        if (!lines.isEmpty() || !posts.isEmpty()) save();
        return posts;
    }

    /**
     * The analyzer over one problem, written like a line of latest.log (so the rules see what they expect).
     */
    private static void check(Analyzer analyzer, JsonObject e) {
        e.addProperty("checked", true);
        String text = "[" + HMS.format(Instant.ofEpochMilli(e.get("lastMs").getAsLong())) + "] [" + str(e, "thread") + "/" + str(e, "level") + "] [" + str(e, "logger") + "/]: " + str(e, "message")
                + (e.has("stack") ? "\n" + str(e, "stack") : "") + "\n";
        try {
            Report r = analyzer.analyze(text, "server log", false);
            Finding best = null;
            for (List<Finding> fs : List.of(r.root, r.fallout, r.info))
                for (Finding f : fs) {
                    if (f.rule.generic) continue;
                    if (best == null || f.rule.severityRank() > best.rule.severityRank()) best = f;
                }
            if (best != null) {
                e.addProperty("ruleId", best.rule.id);
                e.addProperty("ruleTitle", Redactor.clean(best.title, 200));
                e.addProperty("severity", best.rule.severity);
                if (best.action != null && !best.action.isBlank())
                    e.addProperty("action", Redactor.clean(best.action, 400));
                if (best.explanation != null && !best.explanation.isBlank())
                    e.addProperty("explanation", Redactor.clean(best.explanation, 600));
            }
        } catch (RuntimeException ex) {
            // a broken rule must not stop the watch
        }
    }

    /**
     * Counts per 10 minutes for the last 24 hours: [[startMs, count], ...].
     */
    private static void bump(JsonObject e, long t) {
        JsonArray h = e.getAsJsonArray("hours");
        long hour = t / BUCKET_MS * BUCKET_MS;
        if (!h.isEmpty()) {
            JsonArray lastRow = h.get(h.size() - 1).getAsJsonArray();
            if (lastRow.get(0).getAsLong() == hour) {
                lastRow.set(1, new JsonPrimitive(lastRow.get(1).getAsInt() + 1));
                return;
            }
        }
        JsonArray row = new JsonArray();
        row.add(hour);
        row.add(1);
        h.add(row);
        while (h.size() > 144) h.remove(0);
    }

    /**
     * How often it happened in the last hour (10-minute steps).
     */
    static int lastHour(JsonObject e, long now) {
        int n = 0;
        for (JsonElement r : e.getAsJsonArray("hours"))
            if (r.getAsJsonArray().get(0).getAsLong() + BUCKET_MS > now - 3_600_000L)
                n += r.getAsJsonArray().get(1).getAsInt();
        return n;
    }

    /**
     * Full: forget the quietest problem that has not been seen for the longest time (muted ones last).
     */
    private void evictOne() {
        String victim = null;
        long oldest = Long.MAX_VALUE;
        for (JsonObject e : entries.values()) {
            long t = e.get("lastMs").getAsLong() + (e.has("mutedAtMs") ? KEEP_QUIET_MS : 0);
            if (t < oldest) {
                oldest = t;
                victim = e.get("key").getAsString();
            }
        }
        if (victim != null) entries.remove(victim);
    }

    /**
     * Mutes (no Discord, listed last) or unmutes a problem. False when it is not known (any more).
     */
    public synchronized boolean mute(String key, boolean muted, long now) {
        JsonObject e = entries.get(key);
        if (e == null) return false;
        if (muted) e.addProperty("mutedAtMs", now);
        else e.remove("mutedAtMs");
        save();
        return true;
    }

    /**
     * Forgets a problem; if it happens again it comes back as new.
     */
    public synchronized boolean delete(String key) {
        boolean r = entries.remove(key) != null;
        if (r) save();
        return r;
    }

    /**
     * For the panel: newest first, muted ones last; with the count of the last hour and lines dropped under load.
     */
    public synchronized JsonObject json(long now) {
        List<JsonObject> list = new ArrayList<>();
        for (JsonObject e : entries.values()) {
            JsonObject c = e.deepCopy();
            c.addProperty("lastHour", lastHour(e, now));
            c.remove("checked");
            list.add(c);
        }
        list.sort((a, b) -> {
            int m = Boolean.compare(a.has("mutedAtMs"), b.has("mutedAtMs"));
            return m != 0 ? m : Long.compare(b.get("lastMs").getAsLong(), a.get("lastMs").getAsLong());
        });
        JsonArray a = new JsonArray();
        list.forEach(a::add);
        JsonObject o = new JsonObject();
        o.add("problems", a);
        o.addProperty("dropped", dropped.get());
        return o;
    }

    /**
     * All problems (copies), for the correlation finder.
     */
    public synchronized List<JsonObject> snapshot() {
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject e : entries.values()) out.add(e.deepCopy());
        return out;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private synchronized void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 5_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            if (o.get("problems") instanceof JsonArray a) for (JsonElement e : a) {
                if (!(e instanceof JsonObject x) || !x.has("key") || !x.has("lastMs") || !x.has("hours") || entries.size() >= MAX_ENTRIES)
                    continue;
                entries.put(x.get("key").getAsString(), x);
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("log-watch.json could not be read; starting fresh");
            entries.clear();
        }
    }

    private synchronized void save() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        entries.values().forEach(a::add);
        o.add("problems", a);
        try {
            SuspectsRunner.writeAtomic(file, new GsonBuilder().disableHtmlEscaping().create().toJson(o) + "\n");
        } catch (IOException e) {
            warn.accept("could not save log-watch.json: " + e.getMessage());
        }
    }
}
