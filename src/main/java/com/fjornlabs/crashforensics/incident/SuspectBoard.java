package com.fjornlabs.crashforensics.incident;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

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

    private record Entry(String kind, String dim, int cx, int cz, int count, String by, long atMs) {}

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
    private static final String[] KINDS = {"suspect", "repeat", "mod"};
    private static String arrayOf(String kind) { return switch (kind) { case "repeat" -> "repeatSpots"; case "mod" -> "modSuspects"; default -> "chunkPeaks"; }; }
    private static String countOf(String kind) { return switch (kind) { case "repeat" -> "incidents"; case "mod" -> "count"; default -> "players"; }; }
    private static boolean validKind(String k) { return "suspect".equals(k) || "repeat".equals(k) || "mod".equals(k); }

    /** The identity of a report row, or null if the row is malformed. */
    private static String idOf(String kind, JsonObject p) {
        if (kind.equals("mod")) return p.has("key") ? p.get("key").getAsString() + ":0:0" : null;
        return p.has("dim") && p.has("cx") && p.has("cz") ? p.get("dim").getAsString() + ":" + p.get("cx").getAsInt() + ":" + p.get("cz").getAsInt() : null;
    }
    private static String idOf(String dim, int cx, int cz) { return dim + ":" + cx + ":" + cz; }

    public synchronized void setRaw(JsonObject report) { raw = report == null ? new JsonObject() : report; }

    private JsonObject find(String kind, String dim, int cx, int cz) {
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
            if (d.kind.equals(kind) && idOf(d.dim, d.cx, d.cz).equals(id)) return now <= d.count;
        }
        return false;
    }

    /** The report without dismissed rows. */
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
        return out;
    }

    public synchronized String filteredJson() { return GSON.toJson(filtered()).replace("\n", "").replace("  ", ""); }

    /** Dismisses a suspect that exists in the current report. Throws Refused if it does not. */
    public synchronized void dismiss(String kind, String dim, int cx, int cz, String by) {
        if (!validKind(kind)) throw new Refused("unknown suspect kind");
        JsonObject p = find(kind, dim, cx, cz);
        if (p == null) throw new Refused("That suspect is not in the list any more.");
        int count = p.has(countOf(kind)) ? p.get(countOf(kind)).getAsInt() : 0;
        dismissed.removeIf(d -> d.kind.equals(kind) && d.dim.equals(dim) && d.cx == cx && d.cz == cz);
        if (dismissed.size() >= MAX_DISMISSED) dismissed.remove(0);
        dismissed.add(new Entry(kind, dim, cx, cz, count, Text.note(by, 40), clock.getAsLong()));
        save();
    }

    public synchronized void restore(String kind, String dim, int cx, int cz) {
        if (!validKind(kind)) throw new Refused("unknown suspect kind");
        if (!dismissed.removeIf(d -> d.kind.equals(kind) && d.dim.equals(dim) && d.cx == cx && d.cz == cz))
            throw new Refused("That suspect was not dismissed.");
        save();
    }

    /** Dismissed list for the panel, newest first. */
    public synchronized JsonArray dismissedJson() {
        JsonArray out = new JsonArray();
        for (int i = dismissed.size() - 1; i >= 0; i--) {
            Entry d = dismissed.get(i);
            JsonObject o = new JsonObject();
            o.addProperty("kind", d.kind); o.addProperty("dim", d.dim);
            o.addProperty("cx", d.cx); o.addProperty("cz", d.cz);
            o.addProperty("count", d.count); o.addProperty("by", d.by); o.addProperty("atMs", d.atMs);
            JsonObject p = find(d.kind, d.dim, d.cx, d.cz);
            if (d.kind.equals("mod")) {
                String[] k = d.dim.split(":", 2);
                o.addProperty("modKind", k[0]); o.addProperty("mod", k.length > 1 ? k[1] : d.dim);
                if (p != null) o.addProperty("now", p.has("count") ? p.get("count").getAsInt() : 0);
            } else if (p != null) {
                o.addProperty("blockX", p.has("blockX") ? p.get("blockX").getAsInt() : d.cx * 16 + 8);
                o.addProperty("blockZ", p.has("blockZ") ? p.get("blockZ").getAsInt() : d.cz * 16 + 8);
                o.addProperty("now", p.has(countOf(d.kind)) ? p.get(countOf(d.kind)).getAsInt() : 0);
            } else {
                o.addProperty("blockX", d.cx * 16 + 8); o.addProperty("blockZ", d.cz * 16 + 8);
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
                        o.get("count").getAsInt(), Text.note(o.get("by").getAsString(), 40), o.get("atMs").getAsLong()));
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
                o.addProperty("kind", d.kind); o.addProperty("dim", d.dim); o.addProperty("cx", d.cx); o.addProperty("cz", d.cz);
                o.addProperty("count", d.count); o.addProperty("by", d.by); o.addProperty("atMs", d.atMs);
                a.add(o);
            }
            Files.writeString(tmp, GSON.toJson(a), StandardCharsets.UTF_8);
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException e) {
            warn.accept("could not save dismissed-suspects.json: " + e.getMessage());
        }
    }
}
