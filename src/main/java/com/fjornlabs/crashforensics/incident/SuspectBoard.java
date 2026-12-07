package com.fjornlabs.crashforensics.incident;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Holds the latest suspects report and the list of suspects staff dismissed. Plain Java, thread-safe.
 * A dismissed suspect stays hidden while no more players (kind "suspect") or incidents (kind "repeat") are
 * involved than when it was dismissed; if more are affected it shows up again. The counts are taken from the
 * server's own report, never from the client.
 */
public final class SuspectBoard {
    public static final int MAX_DISMISSED = 500;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    /**
     * deleted = hidden for good (until restored); otherwise hidden while the count is not above the dismissed one.
     */
    private record Entry(String kind, String dim, int cx, int cz, int count, String by, long atMs, boolean deleted) {
    }

    private final Path file;
    private final Consumer<String> warn;
    private final LongSupplier clock;
    private final List<Entry> dismissed = new ArrayList<>();
    private JsonObject raw = new JsonObject();

    public SuspectBoard(Path file, LongSupplier clock, Consumer<String> warn) {
        this.file = file;
        this.clock = clock;
        this.warn = warn;
        load();
    }

    // Kinds: "suspect" (shared chunk), "repeat" (one player's repeat spot), "mod" (see ModSuspects). A mod alert is identified by
    // its key ("blamed:modid" / "diff:modid"), stored in the dim field of a dismissed entry with cx = cz = 0.
    private static final String[] KINDS = {"suspect", "repeat", "mod", "system"};

    private static String arrayOf(String kind) {
        return switch (kind) {
            case "repeat" -> "repeatSpots";
            case "mod" -> "modSuspects";
            case "system" -> "systemAlerts";
            default -> "chunkPeaks";
        };
    }

    private static String countOf(String kind) {
        return switch (kind) {
            case "repeat", "system" -> "incidents";
            case "mod" -> "count";
            default -> "players";
        };
    }

    private static boolean validKind(String k) {
        return "suspect".equals(k) || "repeat".equals(k) || "mod".equals(k) || "system".equals(k) || "spike".equals(k);
    }

    /**
     * The crash spike is one object, not a list; its dismiss key is always this one.
     */
    public static final String SPIKE_KEY = "spike:current";

    /**
     * The identity of a report row, or null if the row is malformed.
     */
    private static String idOf(String kind, JsonObject p) {
        if (kind.equals("mod") || kind.equals("system"))
            return p.has("key") ? p.get("key").getAsString() + ":0:0" : null;
        return p.has("dim") && p.has("cx") && p.has("cz") ? p.get("dim").getAsString() + ":" + p.get("cx").getAsInt() + ":" + p.get("cz").getAsInt() : null;
    }

    private static String idOf(String dim, int cx, int cz) {
        return dim + ":" + cx + ":" + cz;
    }

    public synchronized void setRaw(JsonObject report) {
        raw = report == null ? new JsonObject() : report;
        forgetGoneDeletes();
    }

    /**
     * A deleted alert leaves only its key behind, and only while the alert still exists in the report (so it does not come
     * back at the next recalculation). Once it is gone from the report by itself, the key goes too: no trace is left.
     */
    private void forgetGoneDeletes() {
        if (raw.size() == 0) return;   // no report yet (just started): nothing to compare with
        boolean changed = dismissed.removeIf(d -> d.deleted && !d.kind.equals("spike") && find(d.kind, d.dim, d.cx, d.cz) == null);
        if (changed) save();
    }

    private JsonObject find(String kind, String dim, int cx, int cz) {
        if (kind.equals("spike")) return raw.get("spike") instanceof JsonObject s && dim.equals(SPIKE_KEY) ? s : null;
        JsonElement arr = raw.get(arrayOf(kind));
        if (!(arr instanceof JsonArray a)) return null;
        String want = idOf(dim, cx, cz);
        for (JsonElement e : a) if (e instanceof JsonObject p && want.equals(idOf(kind, p))) return p;
        return null;
    }

    private boolean hidden(String kind, JsonObject p) {
        String id = idOf(kind, p);
        int now = p.has(countOf(kind)) ? p.get(countOf(kind)).getAsInt() : 0;
        for (Entry d : dismissed) {
            if (d.kind.equals(kind) && idOf(d.dim, d.cx, d.cz).equals(id)) return d.deleted || now <= d.count;
        }
        return false;
    }

    /**
     * The report without dismissed rows.
     */
    public synchronized JsonObject filtered() {
        JsonObject out = raw.deepCopy();
        for (String kind : KINDS) {
            JsonElement arr = raw.get(arrayOf(kind));
            if (!(arr instanceof JsonArray a)) continue;
            JsonArray keep = new JsonArray();
            for (JsonElement e : a) {
                if (e instanceof JsonObject p && idOf(kind, p) != null && hidden(kind, p)) continue;
                keep.add(e.deepCopy());
            }
            out.add(arrayOf(kind), keep);
        }
        // the crash spike: hidden while dismissed / deleted; once it is over, its entry goes, so the next spike shows again
        if (raw.get("spike") instanceof JsonObject s) {
            int now = s.has("lastHour") ? s.get("lastHour").getAsInt() : 0;
            for (Entry d : dismissed)
                if (d.kind.equals("spike") && (d.deleted || now <= d.count)) {
                    out.remove("spike");
                    break;
                }
        } else if (dismissed.removeIf(d -> d.kind.equals("spike"))) save();
        return out;
    }

    public synchronized void dismiss(String kind, String dim, int cx, int cz, String by) {
        dismiss(kind, dim, cx, cz, by, false);
    }

    /**
     * Dismisses (comes back when it gets worse) or deletes (stays hidden until restored) an alert that exists in the
     * current report. Throws Refused if it does not.
     */
    public synchronized void dismiss(String kind, String dim, int cx, int cz, String by, boolean delete) {
        if (!validKind(kind)) throw new Refused("unknown suspect kind");
        JsonObject p = find(kind, dim, cx, cz);
        if (p == null && delete && dismissed.removeIf(d -> d.kind.equals(kind) && d.dim.equals(dim) && d.cx == cx && d.cz == cz)) {
            save();   // a dismissed alert that is gone from the data by now: nothing left to hide, just drop its entry
            return;
        }
        if (p == null) throw new Refused("That alert is not in the list any more.");
        String countKey = kind.equals("spike") ? "lastHour" : countOf(kind);
        int count = p.has(countKey) ? p.get(countKey).getAsInt() : 0;
        dismissed.removeIf(d -> d.kind.equals(kind) && d.dim.equals(dim) && d.cx == cx && d.cz == cz);
        if (dismissed.size() >= MAX_DISMISSED) dismissed.remove(0);
        dismissed.add(new Entry(kind, dim, cx, cz, count, Text.note(by, 40), clock.getAsLong(), delete));
        save();
    }

    public synchronized void restore(String kind, String dim, int cx, int cz) {
        if (!validKind(kind)) throw new Refused("unknown suspect kind");
        if (!dismissed.removeIf(d -> d.kind.equals(kind) && d.dim.equals(dim) && d.cx == cx && d.cz == cz))
            throw new Refused("That suspect was not dismissed.");
        save();
    }

    /**
     * Dismissed list for the panel, newest first.
     */
    public synchronized JsonArray dismissedJson() {
        JsonArray out = new JsonArray();
        for (int i = dismissed.size() - 1; i >= 0; i--) {
            Entry d = dismissed.get(i);
            if (d.deleted) continue;   // deleted alerts are gone: not listed anywhere
            JsonObject o = new JsonObject();
            o.addProperty("kind", d.kind);
            o.addProperty("dim", d.dim);
            o.addProperty("cx", d.cx);
            o.addProperty("cz", d.cz);
            o.addProperty("count", d.count);
            o.addProperty("by", d.by);
            o.addProperty("atMs", d.atMs);
            o.addProperty("deleted", d.deleted);
            JsonObject p = find(d.kind, d.dim, d.cx, d.cz);
            if (d.kind.equals("spike")) {
                o.addProperty("label", "crash spike (" + d.count + " incidents in an hour)");
            } else if (d.kind.equals("system")) {
                o.addProperty("label", d.dim.replaceFirst("^sys:", "").replace('/', ' ').replace('-', ' '));
                if (p != null) o.addProperty("now", p.has("incidents") ? p.get("incidents").getAsInt() : 0);
            } else if (d.kind.equals("mod")) {
                String[] k = d.dim.split(":", 2);
                o.addProperty("modKind", k[0]);
                o.addProperty("mod", k.length > 1 ? k[1] : d.dim);
                if (p != null) o.addProperty("now", p.has("count") ? p.get("count").getAsInt() : 0);
            } else if (p != null) {
                o.addProperty("blockX", p.has("blockX") ? p.get("blockX").getAsInt() : d.cx * 16 + 8);
                o.addProperty("blockZ", p.has("blockZ") ? p.get("blockZ").getAsInt() : d.cz * 16 + 8);
                o.addProperty("now", p.has(countOf(d.kind)) ? p.get(countOf(d.kind)).getAsInt() : 0);
            } else {
                o.addProperty("blockX", d.cx * 16 + 8);
                o.addProperty("blockZ", d.cz * 16 + 8);
            }
            out.add(o);
        }
        return out;
    }

    // ---------------------------------------------------------------- persistence

    private void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 1_000_000) return;
            JsonElement e = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!(e instanceof JsonArray a)) return;
            for (JsonElement x : a) {
                if (!(x instanceof JsonObject o) || dismissed.size() >= MAX_DISMISSED) continue;
                String kind = o.get("kind").getAsString();
                if (!validKind(kind)) continue;
                dismissed.add(new Entry(kind, o.get("dim").getAsString(), o.get("cx").getAsInt(), o.get("cz").getAsInt(),
                        o.get("count").getAsInt(), Text.note(o.get("by").getAsString(), 40), o.get("atMs").getAsLong(),
                        o.has("deleted") && o.get("deleted").getAsBoolean()));
            }
        } catch (IOException | RuntimeException ex) {
            warn.accept("dismissed-suspects.json could not be read, starting empty: " + ex.getMessage());
            dismissed.clear();
        }
    }

    private void save() {
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.createDirectories(file.toAbsolutePath().getParent());
            JsonArray a = new JsonArray();
            for (Entry d : dismissed) {
                JsonObject o = new JsonObject();
                o.addProperty("kind", d.kind);
                o.addProperty("dim", d.dim);
                o.addProperty("cx", d.cx);
                o.addProperty("cz", d.cz);
                o.addProperty("count", d.count);
                o.addProperty("by", d.by);
                o.addProperty("atMs", d.atMs);
                if (d.deleted) o.addProperty("deleted", true);
                a.add(o);
            }
            Files.writeString(tmp, GSON.toJson(a), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            warn.accept("could not save dismissed-suspects.json: " + e.getMessage());
        }
    }
}
