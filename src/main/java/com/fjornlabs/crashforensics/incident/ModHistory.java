package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/**
 * The server's mod list over time (crash-forensics/mod-history.json): at every start the current list is compared with
 * the last one, and added / removed / updated mods are recorded with the time. For the panel, each change gets the
 * incident rate in the 7 days before and after it (or until the next change), so "did crashes go up after we updated X"
 * is answered at a glance. Bounded (last 200 changes).
 */
public final class ModHistory {
    private static final int MAX_ENTRIES = 200;
    private static final long WINDOW_MS = 7L * 86_400_000L;

    private final Path file;
    private final Consumer<String> warn;
    private Map<String, String> last = new TreeMap<>();
    private final List<JsonObject> entries = new ArrayList<>();

    public ModHistory(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    /**
     * Called at start with the server's mods. Returns how many mods changed (0 the very first time: that is the baseline).
     */
    public synchronized int record(Map<String, String> current, long nowMs) {
        boolean first = last.isEmpty() && entries.isEmpty();
        JsonArray changes = new JsonArray();
        for (var e : current.entrySet()) {
            String before = last.get(e.getKey());
            if (before == null) changes.add(change(e.getKey(), null, e.getValue()));
            else if (!before.equals(e.getValue())) changes.add(change(e.getKey(), before, e.getValue()));
        }
        for (var e : last.entrySet())
            if (!current.containsKey(e.getKey())) changes.add(change(e.getKey(), e.getValue(), null));
        last = new TreeMap<>(current);
        if (first) {
            save();
            return 0;
        }
        if (changes.isEmpty()) return 0;
        JsonObject entry = new JsonObject();
        entry.addProperty("atMs", nowMs);
        entry.add("changes", changes);
        entries.add(entry);
        while (entries.size() > MAX_ENTRIES) entries.remove(0);
        save();
        return changes.size();
    }

    /**
     * The first recorded change after afterMs: of this mod (mod given), or of any mod (mod null). 0 when there is none.
     */
    public synchronized long changedAfter(String mod, long afterMs) {
        for (JsonObject e : entries) {
            long at = e.get("atMs").getAsLong();
            if (at <= afterMs) continue;
            if (mod == null) return at;
            if (e.get("changes") instanceof JsonArray cs)
                for (JsonElement c : cs)
                    if (c instanceof JsonObject co && mod.equals(co.has("mod") ? co.get("mod").getAsString() : "")) return at;
        }
        return 0;
    }

    /**
     * When this mod got this version (the newest recorded change to it), or 0 when it has had it since the first start.
     */
    public synchronized long versionSince(String mod, String version) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            JsonObject e = entries.get(i);
            if (e.get("changes") instanceof JsonArray cs)
                for (JsonElement c : cs)
                    if (c instanceof JsonObject co && mod.equals(co.has("mod") ? co.get("mod").getAsString() : "")
                            && co.has("to") && co.get("to").getAsString().equals(version))
                        return e.get("atMs").getAsLong();
        }
        return 0;
    }

    private static JsonObject change(String mod, String from, String to) {
        JsonObject c = new JsonObject();
        c.addProperty("mod", mod);
        if (from != null) c.addProperty("from", from);
        if (to != null) c.addProperty("to", to);
        c.addProperty("kind", from == null ? "added" : to == null ? "removed" : "updated");
        return c;
    }

    /**
     * Mods (by id, with their current version) whose recorded "added" or "updated" change to exactly that version has no
     * changelog info yet: the ones worth looking up. At most the 30 newest entries are looked at.
     */
    public synchronized Set<String> needingInfo(Map<String, String> current) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = entries.size() - 1; i >= 0 && i >= entries.size() - 30; i--) {
            for (JsonElement c : entries.get(i).getAsJsonArray("changes")) {
                JsonObject ch = c.getAsJsonObject();
                String mod = ch.get("mod").getAsString(), to = ch.has("to") ? ch.get("to").getAsString() : null;
                if (to != null && !ch.has("info") && to.equals(current.get(mod))) out.add(mod);
            }
        }
        return out;
    }

    /**
     * Stores the changelog info (see ModChangelogs) on every change to the mod's current version that has none yet.
     */
    public synchronized void annotate(Map<String, String> current, Map<String, JsonObject> info) {
        boolean changed = false;
        for (JsonObject e : entries)
            for (JsonElement c : e.getAsJsonArray("changes")) {
                JsonObject ch = c.getAsJsonObject();
                String mod = ch.get("mod").getAsString(), to = ch.has("to") ? ch.get("to").getAsString() : null;
                JsonObject in = info.get(mod);
                if (in != null && to != null && !ch.has("info") && to.equals(current.get(mod))) {
                    ch.add("info", in.deepCopy());
                    changed = true;
                }
            }
        if (changed) save();
    }

    /**
     * Removes one recorded change (by its time) for good. Returns false if there is none at that time.
     */
    public synchronized boolean delete(long atMs) {
        boolean removed = entries.removeIf(e -> e.has("atMs") && e.get("atMs").getAsLong() == atMs);
        if (removed) save();
        return removed;
    }

    /**
     * Forgets changes older than the cut-off (the incidents they could be compared with are gone by then). Returns how many.
     */
    public synchronized int prune(long olderThanMs) {
        int before = entries.size();
        entries.removeIf(e -> !e.has("atMs") || e.get("atMs").getAsLong() < olderThanMs);
        if (entries.size() != before) save();
        return before - entries.size();
    }

    /**
     * Newest first, each with incidents per day before and after it (all kinds, and server crashes on their own).
     */
    public synchronized JsonArray json(List<IncidentView> views, long nowMs) {
        JsonArray out = new JsonArray();
        for (int i = entries.size() - 1; i >= 0; i--) {
            JsonObject e = entries.get(i).deepCopy();
            long t = e.get("atMs").getAsLong();
            long prev = i > 0 ? entries.get(i - 1).get("atMs").getAsLong() : Long.MIN_VALUE;
            long next = i + 1 < entries.size() ? entries.get(i + 1).get("atMs").getAsLong() : Long.MAX_VALUE;
            long beforeFrom = Math.max(t - WINDOW_MS, prev), afterTo = Math.min(Math.min(t + WINDOW_MS, next), nowMs);
            rate(e, "before", views, beforeFrom, t);
            rate(e, "after", views, t, afterTo);
            out.add(e);
        }
        return out;
    }

    static void rate(JsonObject e, String key, List<IncidentView> views, long from, long to) {
        double days = Math.max(0, to - from) / 86_400_000.0;
        int all = 0, server = 0;
        for (IncidentView v : views) {
            if (v.timeMs() < from || v.timeMs() >= to || "report".equals(v.category()))
                continue;   // bug reports are not crashes
            all++;
            if ("server".equals(v.category())) server++;
        }
        JsonObject r = new JsonObject();
        r.addProperty("days", Math.round(days * 10) / 10.0);
        r.addProperty("incidents", all);
        r.addProperty("serverCrashes", server);
        r.addProperty("perDay", days < 0.04 ? -1 : Math.round(all / days * 10) / 10.0);   // under ~1 hour: too short to say
        e.add(key, r);
    }

    private synchronized void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 2_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            if (o.get("current") instanceof JsonObject c)
                for (var e : c.entrySet()) last.put(e.getKey(), e.getValue().getAsString());
            if (o.get("changes") instanceof JsonArray a)
                for (JsonElement e : a) if (e instanceof JsonObject x && entries.size() < MAX_ENTRIES) entries.add(x);
        } catch (IOException | RuntimeException e) {
            warn.accept("mod-history.json could not be read; starting a new history");
            last.clear();
            entries.clear();
        }
    }

    private void save() {
        JsonObject o = new JsonObject();
        JsonObject c = new JsonObject();
        last.forEach(c::addProperty);
        o.add("current", c);
        JsonArray a = new JsonArray();
        entries.forEach(a::add);
        o.add("changes", a);
        try {
            SuspectsRunner.writeAtomic(file, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(o) + "\n");
        } catch (IOException e) {
            warn.accept("could not save mod-history.json: " + e.getMessage());
        }
    }
}
