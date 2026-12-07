package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Maintenance mode: planned restarts and downtime do not become incidents. While it is on, disconnects, mass
 * disconnects, lag and health events are not recorded, and a restart in that time is not an unclean stop. Real crash
 * reports are still recorded (with a note). Kept in crash-forensics/maintenance.json so it survives the restart it is
 * usually for. Thread-safe.
 */
public final class Maintenance {
    private final Path file;
    private volatile long startMs, untilMs;
    private volatile String by = "";

    public Maintenance(Path file) {
        this.file = file;
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 10_000) {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                startMs = o.has("startMs") ? o.get("startMs").getAsLong() : 0;
                untilMs = o.has("untilMs") ? o.get("untilMs").getAsLong() : 0;
                by = o.has("by") ? o.get("by").getAsString() : "";
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    public boolean active(long nowMs) {
        return nowMs < untilMs && nowMs >= startMs;
    }

    /** Whether a moment lay inside the (last) maintenance window, e.g. when the last run stopped. */
    public boolean covered(long atMs) {
        return atMs >= startMs && atMs <= untilMs;
    }

    public long untilMs() {
        return untilMs;
    }

    public String by() {
        return by;
    }

    /**
     * Starts (or extends, or with minutes 0 ends) maintenance mode.
     */
    public synchronized void set(int minutes, String who, long nowMs) {
        if (minutes <= 0) untilMs = nowMs;
        else {
            if (!active(nowMs)) startMs = nowMs;
            untilMs = nowMs + Math.min(24 * 60, minutes) * 60_000L;
            by = who == null ? "" : who;
        }
        JsonObject o = new JsonObject();
        o.addProperty("startMs", startMs);
        o.addProperty("untilMs", untilMs);
        o.addProperty("by", by);
        try {
            SuspectsRunner.writeAtomic(file, o + "\n");
        } catch (IOException ignored) {
        }
    }

    public JsonObject json(long nowMs) {
        JsonObject o = new JsonObject();
        o.addProperty("active", active(nowMs));
        if (active(nowMs)) {
            o.addProperty("untilMs", untilMs);
            o.addProperty("by", by);
        }
        return o;
    }
}
