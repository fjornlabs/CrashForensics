package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * How long each server start took (crash-forensics/startups.json, the last 50): from the Java process starting to the
 * server accepting players, split into loading (Java, NeoForge, mods) and preparing the worlds. A start much slower than
 * usual is reported, with whether the mods changed since the run before. Thread-safe.
 */
public final class StartupLog {
    private static final int KEEP = 50, MIN_HISTORY = 3;

    /**
     * loadMs = process start until the server began starting; worldMs = from then until it accepted players.
     */
    public record Start(long atMs, long loadMs, long worldMs, int mods, boolean modsChanged) {
        long totalMs() {
            return loadMs + worldMs;
        }
    }

    private final Path file;
    private final Consumer<String> warn;
    private final List<Start> starts = new ArrayList<>();

    public StartupLog(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    /**
     * Records this start. @return the health event (kind slow-start) if it was much slower than usual, else null.
     */
    public synchronized JsonObject record(Start s) {
        List<Long> before = new ArrayList<>();
        for (int i = Math.max(0, starts.size() - 10); i < starts.size(); i++) before.add(starts.get(i).totalMs());
        starts.add(s);
        while (starts.size() > KEEP) starts.remove(0);
        save();
        if (before.size() < MIN_HISTORY) return null;
        long usual = median(before);
        if (s.totalMs() < Math.max(usual * 3 / 2, usual + 30_000)) return null;
        JsonObject o = new JsonObject();
        o.addProperty("kind", "slow-start");
        o.addProperty("title", "Slow server start");
        StringBuilder t = new StringBuilder(String.format(Locale.ROOT, "This start took %s; usually it takes about %s. Loading (Java, NeoForge and the mods) took %s, preparing the worlds %s.",
                secs(s.totalMs()), secs(usual), secs(s.loadMs), secs(s.worldMs)));
        if (s.modsChanged)
            t.append(" The mods changed since the last start (see the Mods tab): a new or updated mod is the first thing to suspect.");
        else
            t.append(" The mods did not change. A slow disk, too little memory (lots of garbage collection while loading), a large world being upgraded, or the host being busy are the usual reasons.");
        o.addProperty("explanation", t.toString());
        o.addProperty("value", secs(s.totalMs()));
        o.addProperty("normal", "about " + secs(usual));
        return o;
    }

    public synchronized JsonObject json() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (Start s : starts) a.add(toJson(s));
        o.add("starts", a);
        if (!starts.isEmpty()) {
            List<Long> all = new ArrayList<>();
            for (Start s : starts.subList(Math.max(0, starts.size() - 11), starts.size() - 1)) all.add(s.totalMs());
            if (!all.isEmpty()) o.addProperty("usualMs", median(all));
        }
        return o;
    }

    private static JsonObject toJson(Start s) {
        JsonObject j = new JsonObject();
        j.addProperty("atMs", s.atMs);
        j.addProperty("loadMs", s.loadMs);
        j.addProperty("worldMs", s.worldMs);
        j.addProperty("mods", s.mods);
        if (s.modsChanged) j.addProperty("modsChanged", true);
        return j;
    }

    static String secs(long ms) {
        long s = Math.round(ms / 1000.0);
        return s < 120 ? s + " s" : (s / 60) + " min " + (s % 60) + " s";
    }

    private static long median(List<Long> l) {
        List<Long> s = new ArrayList<>(l);
        s.sort(null);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    private void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 1_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            if (o.get("starts") instanceof JsonArray a) for (JsonElement e : a) {
                JsonObject j = e.getAsJsonObject();
                long load = j.get("loadMs").getAsLong(), world = j.get("worldMs").getAsLong();
                if (load < 0 || world < 0 || load + world > 24 * 3_600_000L) continue;
                starts.add(new Start(j.get("atMs").getAsLong(), load, world, j.has("mods") ? j.get("mods").getAsInt() : 0, j.has("modsChanged") && j.get("modsChanged").getAsBoolean()));
            }
            while (starts.size() > KEEP) starts.remove(0);
        } catch (IOException | RuntimeException e) {
            warn.accept("startups.json could not be read, starting empty");
            starts.clear();
        }
    }

    private void save() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (Start s : starts) a.add(toJson(s));
        o.add("starts", a);
        try {
            SuspectsRunner.writeAtomic(file, o + "\n");
        } catch (IOException e) {
            warn.accept("could not save startups.json: " + e.getMessage());
        }
    }
}
