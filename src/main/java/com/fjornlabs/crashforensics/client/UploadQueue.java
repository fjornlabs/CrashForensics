package com.fjornlabs.crashforensics.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Uploads that could not be sent because the server was not reachable (it crashed, restarted, or the network was down)
 * wait here, in crash-forensics-client/queue/, exactly as they would have been sent, and go out later: at the next game
 * start, when the player joins a server, and every few minutes while the game runs. The server places them by the
 * times in the data (the crash or disconnect time from the player's own logs), not by when they arrive.
 * Bounded: 10 uploads, 40 MB, 14 days (older ones the server would refuse anyway). Several processes (the game and the
 * helper) may use it: a lock file keeps them from sending the same upload twice.
 */
public final class UploadQueue {
    public static final int MAX_ITEMS = 10;
    private static final long MAX_BYTES = 40L * 1024 * 1024, MAX_AGE_MS = 14L * 86_400_000L;

    /**
     * What a flush did: uploads sent (with their incident IDs, if any), dropped (refused by the server), still waiting.
     */
    public record Flushed(List<String> codes, int sent, int dropped, int waiting) {
    }

    private final Path dir;
    /**
     * One sender per process (the file lock below keeps out other processes).
     */
    private static final Object LOCK = new Object();

    public UploadQueue(Path stateDir) {
        this.dir = stateDir.resolve("queue");
    }

    public int size() {
        try (var s = Files.list(dir)) {
            return (int) s.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Keeps an upload body for later. kind: "crash" or "disconnect" (for the log line only).
     */
    public boolean add(JsonObject body, String kind, Consumer<String> log) {
        synchronized (LOCK) {
            return addLocked(body, kind, log);
        }
    }

    private boolean addLocked(JsonObject body, String kind, Consumer<String> log) {
        try {
            Files.createDirectories(dir);
            JsonObject item = new JsonObject();
            item.addProperty("queuedMs", System.currentTimeMillis());
            item.addProperty("kind", kind);
            item.add("body", body);
            String name = "q-" + System.currentTimeMillis() + "-" + Long.toHexString(System.nanoTime() & 0xffffff) + ".json";
            Path tmp = dir.resolve(name + ".tmp");
            Files.writeString(tmp, item.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            prune(log);
            log.accept("the server could not be reached: the " + kind + " upload waits in the queue (" + size() + " waiting) and is sent when the server is back");
            return true;
        } catch (IOException | RuntimeException e) {
            log.accept("could not queue the " + kind + " upload: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Oldest first, dropping what is too old or over the limits (oldest go first).
     */
    private void prune(Consumer<String> log) {
        List<Path> items = items();
        long now = System.currentTimeMillis(), total = 0;
        List<Path> keep = new ArrayList<>();
        for (Path p : items) {
            if (now - mtime(p) > MAX_AGE_MS) {
                delete(p);
                log.accept("dropped a queued upload older than 14 days");
                continue;
            }
            keep.add(p);
        }
        while (keep.size() > MAX_ITEMS) {
            delete(keep.remove(0));
            log.accept("dropped the oldest queued upload (more than " + MAX_ITEMS + " waiting)");
        }
        for (int i = keep.size() - 1; i >= 0; i--) {
            total += size(keep.get(i));
            if (total > MAX_BYTES) {
                delete(keep.get(i));
                log.accept("dropped a queued upload (queue over 40 MB)");
            }
        }
    }

    /**
     * Sends what is waiting, oldest first. Stops at the first upload the server cannot take now (not reachable, busy,
     * rate limit, server error): those stay for the next try. An upload the server refuses as bad is dropped.
     * Never throws. Returns null when another process is sending right now.
     */
    public Flushed flush(ClientConfig cfg, Consumer<String> log) {
        List<String> codes = new ArrayList<>();
        int sent = 0, dropped = 0;
        if (!Files.isDirectory(dir) || !cfg.ready()) return new Flushed(codes, 0, 0, size());
        synchronized (LOCK) {
            try (FileChannel ch = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock lock = ch.tryLock()) {
                if (lock == null) return null;
                {
                    prune(log);
                    for (Path p : items()) {
                        JsonObject item;
                        try {
                            item = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
                        } catch (IOException | RuntimeException e) {
                            delete(p);
                            dropped++;
                            continue;
                        }
                        if (!(item.get("body") instanceof JsonObject body)) {
                            delete(p);
                            dropped++;
                            continue;
                        }
                        String kind = item.has("kind") ? item.get("kind").getAsString() : "crash";
                        body.addProperty("queuedMs", item.has("queuedMs") ? item.get("queuedMs").getAsLong() : mtime(p));
                        UploadClient.Result r = UploadClient.send(cfg, UploadClient.endpoint(cfg.apiUrl), body);
                        if (r.ok()) {
                            delete(p);
                            sent++;
                            if (!r.code().isEmpty()) codes.add(r.code());
                            log.accept("queued " + kind + " upload sent: " + r.message());
                        } else if (UploadClient.transientFailure(r.status())) {
                            log.accept("queued uploads still waiting: " + r.message());
                            break;
                        } else {
                            delete(p);
                            dropped++;
                            log.accept("queued " + kind + " upload refused by the server and dropped: " + r.message());
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.accept("queue not sent: " + e.getClass().getSimpleName());
            }
        }
        return new Flushed(codes, sent, dropped, size());
    }

    private List<Path> items() {
        try (var s = Files.list(dir)) {
            return new ArrayList<>(s.filter(p -> p.getFileName().toString().startsWith("q-") && p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList());
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    private static void delete(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }
}
