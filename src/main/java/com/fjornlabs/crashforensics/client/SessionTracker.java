package com.fjornlabs.crashforensics.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Remembers whether the previous game session ended cleanly. session.json (the marker) exists while the game runs and is
 * deleted on a clean shutdown; state.json keeps the previous start time and what was already uploaded.
 */
public final class SessionTracker {
    /**
     * startMs 0 = there was no previous session on record.
     */
    public record Previous(long startMs, boolean unclean, long lastAliveMs, String server, String lastUploadedKey) {
    }

    private final Path marker, state, dir;

    /**
     * The folder holding the session files (and the upload queue).
     */
    public Path dir() {
        return dir;
    }

    private long startMs;
    private String server = "";

    public SessionTracker(Path dir) {
        this.dir = dir;
        this.marker = dir.resolve("session.json");
        this.state = dir.resolve("state.json");
    }

    /**
     * Reads what the previous session left behind, then records this one as started.
     */
    public synchronized Previous begin(long now) {
        JsonObject m = read(marker), s = read(state);
        long prevStart = m != null ? lng(m, "startMs", 0) : (s != null ? lng(s, "lastStartMs", 0) : 0);
        long alive = m != null ? lng(m, "lastAliveMs", prevStart) : 0;
        String srv = m != null ? str(m, "server") : "";
        String uploaded = s != null ? str(s, "lastUploadedKey") : "";
        startMs = now;
        writeState(now, uploaded);
        writeMarker(now);
        return new Previous(prevStart, m != null, alive, srv, uploaded);
    }

    /**
     * How often a running game records that it is still alive. Short, so "last sign of life" is close to the real end.
     */
    public static final int HEARTBEAT_SECONDS = 10;

    public synchronized void heartbeat(long now) {
        writeMarker(now);
    }

    public synchronized void setServer(String s) {
        server = s == null ? "" : s;
        writeMarker(System.currentTimeMillis());
    }

    /**
     * Removes the marker only if it still belongs to the session that started at startMs (a newer game may have written its own).
     */
    public synchronized void clearIf(long startMs) {
        JsonObject m = read(marker);
        if (m != null && lng(m, "startMs", 0) == startMs) {
            try {
                Files.deleteIfExists(marker);
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Clean shutdown: no crash to report from this session.
     */
    public synchronized void cleanExit() {
        try {
            Files.deleteIfExists(marker);
        } catch (IOException ignored) {
        }
    }

    /**
     * Remembers what was uploaded without touching the recorded start time (also used by the helper process).
     */
    public synchronized void markUploaded(String key) {
        JsonObject s = read(state);
        writeState(s != null ? lng(s, "lastStartMs", startMs) : startMs, key);
    }

    /**
     * What the last session left behind, WITHOUT recording a new session. Used by the helper process after the game has exited.
     */
    public synchronized Previous peek() {
        JsonObject m = read(marker), s = read(state);
        long start = m != null ? lng(m, "startMs", 0) : (s != null ? lng(s, "lastStartMs", 0) : 0);
        return new Previous(start, m != null, m != null ? lng(m, "lastAliveMs", start) : 0, m != null ? str(m, "server") : "", s != null ? str(s, "lastUploadedKey") : "");
    }

    private void writeMarker(long alive) {
        JsonObject o = new JsonObject();
        o.addProperty("startMs", startMs);
        o.addProperty("lastAliveMs", alive);
        o.addProperty("server", server);
        write(marker, o);
    }

    private void writeState(long lastStart, String uploaded) {
        JsonObject o = new JsonObject();
        o.addProperty("lastStartMs", lastStart);
        o.addProperty("lastUploadedKey", uploaded == null ? "" : uploaded);
        write(state, o);
    }

    private static JsonObject read(Path p) {
        try {
            if (!Files.isRegularFile(p) || Files.size(p) > 10_000) return null;
            return JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void write(Path p, JsonObject o) {
        try {
            Files.createDirectories(p.toAbsolutePath().getParent());
            Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
            Files.writeString(tmp, new Gson().toJson(o), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }

    private static long lng(JsonObject o, String k, long d) {
        try {
            return o.get(k).getAsLong();
        } catch (RuntimeException e) {
            return d;
        }
    }

    private static String str(JsonObject o, String k) {
        try {
            return o.get(k).getAsString();
        } catch (RuntimeException e) {
            return "";
        }
    }
}
