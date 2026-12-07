package com.fjornlabs.crashforensics.core;

import com.fjornlabs.crashforensics.incident.IncidentStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Writes each incident into its own folder (incidents/&lt;id&gt;/incident.json) on a background thread, then prunes to the configured limits.
 */
public final class IncidentWriter {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final int MAX_FILE_CHARS = 256 * 1024;

    private final IncidentStore store;
    private final ForensicsConfig cfg;
    private final Consumer<String> warn;
    private final Consumer<String> afterWrite;
    private final AtomicInteger seq = new AtomicInteger();
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CrashForensics-Writer");
        t.setDaemon(true);
        return t;
    });

    /**
     * @param afterWrite called on the writer thread with the id of each incident just written (builds its report)
     */
    public IncidentWriter(IncidentStore store, ForensicsConfig cfg, Consumer<String> afterWrite, Consumer<String> warn) {
        this.store = store;
        this.cfg = cfg;
        this.warn = warn;
        this.afterWrite = afterWrite;
        try {
            Files.createDirectories(store.root());
        } catch (IOException e) {
            warn.accept("could not prepare " + store.root() + ": " + e.getMessage());
        }
    }

    public String newStem(long wallMs, String name) {
        String safe = (name == null ? "unknown" : name).replaceAll("[^A-Za-z0-9_.-]", "_");
        if (safe.length() > 32) safe = safe.substring(0, 32);
        return STAMP.format(Instant.ofEpochMilli(wallMs)) + "_" + safe + "_" + (seq.incrementAndGet() % 1000);
    }

    /**
     * The JSON object must be fully built (server thread) before this call; it is not touched again by the caller.
     */
    public void submit(String stem, JsonObject incident) {
        try {
            exec.execute(() -> write(stem, incident));
        } catch (RuntimeException e) {
            warn.accept("writer rejected incident " + stem + ": " + e.getMessage());
        }
    }

    /**
     * Runs a task on the writer thread, after everything submitted before it. Exceptions are logged, not thrown.
     */
    public void execute(Runnable task) {
        try {
            exec.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    warn.accept("background task failed: " + e);
                }
            });
        } catch (RuntimeException e) {
            warn.accept("writer rejected task: " + e.getMessage());
        }
    }

    /**
     * Waits until everything submitted before this call is written (the writer runs one task at a time, in order).
     * False when that took longer than maxMs.
     */
    public boolean awaitQueued(long maxMs) {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        try {
            exec.execute(done::countDown);
            return done.await(maxMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void write(String stem, JsonObject incident) {
        try {
            String text = gson.toJson(incident);
            if (text.length() > MAX_FILE_CHARS) {
                incident.remove("trail");
                incident.remove("blockEntities");
                incident.addProperty("truncated", true);
                text = gson.toJson(incident);
            }
            store.writeIncident(stem, text + "\n");
            afterWrite.accept(stem);
            prune();
        } catch (IOException | RuntimeException e) {
            warn.accept("failed to write incident " + stem + ": " + e);
        }
    }

    /**
     * Applies the folder count, total size and age limits. Safe to call any time on the writer thread.
     */
    public void prune() {
        int n = store.prune(cfg.maxIncidentFiles, cfg.maxTotalKb * 1024L, cfg.incidentRetentionDays, System.currentTimeMillis());
        if (n > 0) warn.accept("removed " + n + " old incident folder(s) (limits in config.json)");
    }

    /**
     * Waits briefly for queued writes.
     */
    public void close() {
        exec.shutdown();
        try {
            if (!exec.awaitTermination(5, TimeUnit.SECONDS)) exec.shutdownNow();
        } catch (InterruptedException e) {
            exec.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
