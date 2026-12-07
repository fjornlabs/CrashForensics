package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Disk space: a full disk makes saves fail and can corrupt chunks and player data. Measured every 10 minutes on the
 * background thread (never on the server thread): free space on the drive that holds the world, and the size of the
 * world folder. Reports:
 * <ul>
 *   <li>disk-low: less than 2 GB or 5% free (2 points of severity under 1 GB);</li>
 *   <li>disk-filling: at the rate free space went down over the last hours, the disk is full within a day;</li>
 *   <li>world-growth: the world folder grew by 1 GB or more within an hour.</li>
 * </ul>
 * One report per kind per 6 hours. 
 */
public final class DiskWatch {
    public static final long EVERY_MS = 10 * 60_000L;
    private static final long GB = 1L << 30, COOLDOWN_MS = 6 * 3_600_000L, KEEP_MS = 6 * 3_600_000L;
    private static final int MAX_FILES = 300_000;

    /**
     * freeMb/totalMb of the drive; worldMb = -1 if the walk was cut short or failed.
     */
    public record Sample(long t, long freeMb, long totalMb, long worldMb) {
    }

    private final Deque<Sample> history = new ArrayDeque<>();
    private final Map<String, Long> lastFired = new HashMap<>();
    private volatile Sample latest;

    /**
     * IO: call on a background thread. Null if the drive cannot be read.
     */
    public static Sample measure(Path world, long now) {
        try {
            FileStore fs = Files.getFileStore(world);
            long free = fs.getUsableSpace() >> 20, total = fs.getTotalSpace() >> 20;
            return new Sample(now, free, total, folderMb(world));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static long folderMb(Path dir) {
        long[] sum = {0}, files = {0};
        try (Stream<Path> st = Files.walk(dir)) {
            st.limit(MAX_FILES + 1L).forEach(p -> {
                files[0]++;
                try {
                    if (Files.isRegularFile(p)) sum[0] += Files.size(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException | RuntimeException e) {
            return -1;
        }
        return files[0] > MAX_FILES ? -1 : sum[0] >> 20;
    }

    public Sample latest() {
        return latest;
    }

    /**
     * @return the health event (kind disk-low, disk-filling or world-growth), or null.
     */
    public synchronized JsonObject check(Sample s) {
        if (s == null) return null;
        latest = s;
        history.addLast(s);
        while (!history.isEmpty() && history.peekFirst().t < s.t - KEEP_MS) history.removeFirst();
        List<Sample> h = new ArrayList<>(history);

        long lowMb = Math.max(2 * 1024, s.totalMb / 20);
        if (s.freeMb < lowMb && ready("disk-low", s.t)) {
            boolean critical = s.freeMb < 1024;
            return event("disk-low", critical ? "Disk almost full" : "Disk space low",
                    String.format(Locale.ROOT, "Only %s of %s is free on the drive that holds the world. When it runs out, saving fails: chunks, player data and the world can be lost or corrupted, and the server may crash.%s",
                            size(s.freeMb), size(s.totalMb), s.worldMb > 0 ? " The world folder itself uses " + size(s.worldMb) + "." : ""),
                    size(s.freeMb) + " free", "more than " + size(lowMb), s);
        }
        // the rate over at least 2 hours of samples
        Sample old = null;
        for (Sample x : h) if (s.t - x.t >= 2 * 3_600_000L) old = x;
        if (old != null && old.freeMb > s.freeMb) {
            double perHour = (old.freeMb - s.freeMb) / ((s.t - old.t) / 3_600_000.0);
            double hoursLeft = s.freeMb / perHour;
            if (perHour >= 50 && hoursLeft < 24 && ready("disk-filling", s.t))
                return event("disk-filling", "Disk filling up",
                        String.format(Locale.ROOT, "Free space went down by %s per hour over the last %.0f hours. At that rate the drive is full in about %.0f hours. Look for what is writing: the world growing (exploration, pre-generation), backups kept on the same drive, or logs and crash reports piling up.",
                                size(Math.round(perHour)), (s.t - old.t) / 3_600_000.0, hoursLeft),
                        String.format(Locale.ROOT, "about %.0f hours left", hoursLeft), "", s);
        }
        Sample hourAgo = null;
        for (Sample x : h) if (s.t - x.t >= 3_600_000L && x.worldMb > 0) hourAgo = x;
        if (hourAgo != null && s.worldMb > 0 && s.worldMb - hourAgo.worldMb >= 1024 && ready("world-growth", s.t))
            return event("world-growth", "World folder growing fast",
                    String.format(Locale.ROOT, "The world folder grew from %s to %s within about an hour. New chunks are being generated quickly: players exploring far out (elytra, fast travel), a pre-generation running, or a mod creating dimensions. Fine if expected; otherwise set a world border.",
                            size(hourAgo.worldMb), size(s.worldMb)),
                    size(s.worldMb), size(hourAgo.worldMb) + " an hour ago", s);
        return null;
    }

    private boolean ready(String kind, long now) {
        Long last = lastFired.get(kind);
        if (last != null && now - last < COOLDOWN_MS) return false;
        lastFired.put(kind, now);
        return true;
    }

    private static JsonObject event(String kind, String title, String text, String value, String normal, Sample s) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("title", title);
        o.addProperty("explanation", text);
        o.addProperty("value", value);
        if (!normal.isEmpty()) o.addProperty("normal", normal);
        JsonObject d = new JsonObject();
        d.addProperty("freeMb", s.freeMb);
        d.addProperty("totalMb", s.totalMb);
        if (s.worldMb >= 0) d.addProperty("worldMb", s.worldMb);
        o.add("disk", d);
        return o;
    }

    public static String size(long mb) {
        return mb >= 1024 ? String.format(Locale.ROOT, "%.1f GB", mb / 1024.0) : mb + " MB";
    }

    public JsonObject json() {
        Sample s = latest;
        if (s == null) return null;
        JsonObject o = new JsonObject();
        o.addProperty("freeMb", s.freeMb);
        o.addProperty("totalMb", s.totalMb);
        if (s.worldMb >= 0) o.addProperty("worldMb", s.worldMb);
        o.addProperty("atMs", s.t);
        return o;
    }
}
