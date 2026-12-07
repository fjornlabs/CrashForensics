package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * One sample per minute of how the server is doing (TPS, tick time, players, memory), kept for a limited time and saved to
 * crash-forensics/stats.json so the charts survive a restart. Thread-safe; no Minecraft classes.
 */
public final class ServerStats {
    /**
     * t = epoch ms. tps is capped at 20. Memory is the server JVM's heap in MB.
     */
    public record Sample(long t, double tps, double mspt, int players, int heapUsedMb, int heapMaxMb) {
    }

    private static final int HARD_CAP = 10_080;   // 7 days of minutes, whatever the config says
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private final int maxSamples;
    private final long maxAgeMs;
    private final Path file;
    private final Consumer<String> warn;

    /**
     * hours = how long to keep samples (0 = keep only the last few minutes in memory and never write a file).
     */
    public ServerStats(Path file, int hours, Consumer<String> warn) {
        int h = Math.max(0, Math.min(168, hours));
        this.maxAgeMs = h * 3_600_000L;
        this.maxSamples = h == 0 ? 30 : Math.min(HARD_CAP, h * 60 + 5);
        this.file = h == 0 ? null : file;
        this.warn = warn;
    }

    public void load(long nowMs) {
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            if (Files.size(file) > 5_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement e : o.getAsJsonArray("samples")) {
                JsonArray a = e.getAsJsonArray();
                Sample s = new Sample(a.get(0).getAsLong(), a.get(1).getAsDouble(), a.get(2).getAsDouble(), a.get(3).getAsInt(), a.get(4).getAsInt(), a.get(5).getAsInt());
                if (nowMs - s.t() <= maxAgeMs && s.t() <= nowMs + 60_000) add(s, nowMs);
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("stats.json could not be read, starting empty: " + e.getClass().getSimpleName());
        }
    }

    public synchronized void add(Sample s, long nowMs) {
        samples.addLast(s);
        while (samples.size() > maxSamples) samples.pollFirst();
        while (!samples.isEmpty() && maxAgeMs > 0 && nowMs - samples.peekFirst().t() > maxAgeMs) samples.pollFirst();
    }

    public synchronized List<Sample> snapshot() {
        return new ArrayList<>(samples);
    }

    /**
     * Writes the file (called now and then from the writer thread, and at shutdown).
     */
    public void save() {
        if (file == null) return;
        List<Sample> snap = snapshot();
        JsonArray arr = new JsonArray();
        for (Sample s : snap) {
            JsonArray a = new JsonArray();
            a.add(s.t());
            a.add(Math.round(s.tps() * 100) / 100.0);
            a.add(Math.round(s.mspt() * 100) / 100.0);
            a.add(s.players());
            a.add(s.heapUsedMb());
            a.add(s.heapMaxMb());
            arr.add(a);
        }
        JsonObject o = new JsonObject();
        o.add("samples", arr);
        try {
            SuspectsRunner.writeAtomic(file, o.toString());
        } catch (IOException e) {
            warn.accept("could not write stats.json: " + e.getMessage());
        }
    }

    /**
     * TPS as the game reports it: 20 unless a tick takes longer than 50 ms.
     */
    public static double tpsFromMspt(double mspt) {
        return mspt <= 50.0 ? 20.0 : Math.max(0.1, 1000.0 / mspt);
    }
}
