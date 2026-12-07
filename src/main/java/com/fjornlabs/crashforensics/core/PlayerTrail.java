package com.fjornlabs.crashforensics.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded per-player history: recent positions, recently sent chunks, and what the player did lately (placed or broke a
 * block, used an item, opened a container, ran a command...: things the server log does not show). Thread-safe.
 */
public final class PlayerTrail {
    public record PosSample(long wallMs, long tick, String dim, double x, double y, double z) {
    }

    public record ChunkSample(long wallMs, long tick, String dim, int cx, int cz) {
    }

    /**
     * Something the player did. The same action repeated within a few seconds is one entry with a count (firstMs..wallMs).
     */
    public record Action(long firstMs, long wallMs, String text, int count) {
    }

    private static final int MAX_ACTIONS = 400;
    private static final long MERGE_MS = 5_000;

    /**
     * Immutable copy, oldest first.
     */
    public record Snapshot(String name, String uuid, long joinedMs,
                           List<PosSample> positions, List<ChunkSample> chunks, List<Action> actions) {
    }

    private final String name;
    private final String uuid;
    private final long joinedMs;
    private final int maxPositions;
    private final int maxChunks;
    private final ArrayDeque<PosSample> positions = new ArrayDeque<>();
    private final ArrayDeque<ChunkSample> chunks = new ArrayDeque<>();
    private final ArrayDeque<Action> actions = new ArrayDeque<>();
    private volatile long actionVersion;
    private volatile long closedMs = 0;

    public PlayerTrail(String name, String uuid, long joinedMs, int maxPositions, int maxChunks) {
        this.name = name;
        this.uuid = uuid;
        this.joinedMs = joinedMs;
        this.maxPositions = Math.max(1, maxPositions);
        this.maxChunks = Math.max(1, maxChunks);
    }

    public String name() {
        return name;
    }

    public String uuid() {
        return uuid;
    }

    public long joinedMs() {
        return joinedMs;
    }

    /**
     * Wall-clock time the player logged out, or 0 while still online.
     */
    public long closedMs() {
        return closedMs;
    }

    public void markClosed(long wallMs) {
        this.closedMs = wallMs;
    }

    public synchronized void addPosition(long wallMs, long tick, String dim, double x, double y, double z) {
        if (positions.size() >= maxPositions) positions.removeFirst();
        positions.addLast(new PosSample(wallMs, tick, dim, x, y, z));
    }

    public synchronized void addChunk(long wallMs, long tick, String dim, int cx, int cz) {
        if (chunks.size() >= maxChunks) chunks.removeFirst();
        chunks.addLast(new ChunkSample(wallMs, tick, dim, cx, cz));
    }

    /**
     * Records an action; keeps only the last keepMs (and at most 400 entries).
     */
    /** Changes whenever an action is added (to save the lists only when something happened). */
    public long actionVersion() {
        return actionVersion;
    }

    public synchronized void addAction(long wallMs, String text, long keepMs) {
        actionVersion++;
        Action last = actions.peekLast();
        // the same action at another spot counts as a repeat too (mining a row of stone); the entry keeps the last spot
        if (last != null && withoutSpot(last.text()).equals(withoutSpot(text)) && wallMs - last.wallMs() <= MERGE_MS) {
            actions.removeLast();
            actions.addLast(new Action(last.firstMs(), wallMs, text, last.count() + 1));
        } else actions.addLast(new Action(wallMs, wallMs, text, 1));
        while (!actions.isEmpty() && (actions.size() > MAX_ACTIONS || wallMs - actions.peekFirst().wallMs() > keepMs))
            actions.removeFirst();
    }

    private static String withoutSpot(String s) {
        return s.replaceAll(" at -?\\d+, -?\\d+, -?\\d+", "");
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(name, uuid, joinedMs, new ArrayList<>(positions), new ArrayList<>(chunks), new ArrayList<>(actions));
    }
}
