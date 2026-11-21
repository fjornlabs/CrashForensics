package com.fjornlabs.crashforensics.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Bounded per-player history: recent positions and recently sent chunks. Thread-safe. */
public final class PlayerTrail {
    public record PosSample(long wallMs, long tick, String dim, double x, double y, double z) {}

    public record ChunkSample(long wallMs, long tick, String dim, int cx, int cz) {}

    /** Immutable copy, oldest first. */
    public record Snapshot(String name, String uuid, long joinedMs,
                           List<PosSample> positions, List<ChunkSample> chunks) {}

    private final String name;
    private final String uuid;
    private final long joinedMs;
    private final int maxPositions;
    private final int maxChunks;
    private final ArrayDeque<PosSample> positions = new ArrayDeque<>();
    private final ArrayDeque<ChunkSample> chunks = new ArrayDeque<>();
    private volatile long closedMs = 0;

    public PlayerTrail(String name, String uuid, long joinedMs, int maxPositions, int maxChunks) {
        this.name = name;
        this.uuid = uuid;
        this.joinedMs = joinedMs;
        this.maxPositions = Math.max(1, maxPositions);
        this.maxChunks = Math.max(1, maxChunks);
    }

    public String name() { return name; }

    public String uuid() { return uuid; }

    public long joinedMs() { return joinedMs; }

    /** Wall-clock time the player logged out, or 0 while still online. */
    public long closedMs() { return closedMs; }

    public void markClosed(long wallMs) { this.closedMs = wallMs; }

    public synchronized void addPosition(long wallMs, long tick, String dim, double x, double y, double z) {
        if (positions.size() >= maxPositions) positions.removeFirst();
        positions.addLast(new PosSample(wallMs, tick, dim, x, y, z));
    }

    public synchronized void addChunk(long wallMs, long tick, String dim, int cx, int cz) {
        if (chunks.size() >= maxChunks) chunks.removeFirst();
        chunks.addLast(new ChunkSample(wallMs, tick, dim, cx, cz));
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(name, uuid, joinedMs, new ArrayList<>(positions), new ArrayList<>(chunks));
    }
}
