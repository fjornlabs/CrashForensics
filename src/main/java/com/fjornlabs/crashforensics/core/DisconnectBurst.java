package com.fjornlabs.crashforensics.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Mass disconnect: several players leaving within seconds of each other points at the network, a proxy or the host,
 * not at one player's game. Fed every logout; reports when at least 3 players, and at least a quarter of those online,
 * left within 15 seconds. The report is made 30 seconds after the first of them left, so the disconnect reasons are in.
 * One report per 10 minutes. 
 */
public final class DisconnectBurst {
    public static final long WINDOW_MS = 15_000, SETTLE_MS = 30_000, COOLDOWN_MS = 10 * 60_000L;
    private static final int MIN_PLAYERS = 3, KEEP = 200;

    public record Logout(long t, String name) {
    }

    /**
     * A burst ready to report: who left, from when to when, and how many were online just before.
     */
    public record Burst(long fromMs, long toMs, List<String> names, int onlineBefore) {
    }

    private final Deque<Logout> recent = new ArrayDeque<>();
    private Burst pending;
    private long lastReportMs;

    /**
     * @param onlineAfter players still online after this logout
     */
    public synchronized void logout(long t, String name, int onlineAfter) {
        recent.addLast(new Logout(t, name));
        while (recent.size() > KEEP || (!recent.isEmpty() && recent.peekFirst().t < t - WINDOW_MS))
            recent.removeFirst();
        if (t - lastReportMs < COOLDOWN_MS) return;
        int n = recent.size();
        int before = onlineAfter + n;
        if (n < MIN_PLAYERS || n * 4 < before) return;
        List<String> names = new ArrayList<>();
        for (Logout l : recent) if (!names.contains(l.name)) names.add(l.name);
        if (names.size() < MIN_PLAYERS) return;
        long from = recent.peekFirst().t;
        if (pending == null) pending = new Burst(from, t, names, before);
        else {   // still going: widen it
            List<String> all = new ArrayList<>(pending.names);
            for (String x : names) if (!all.contains(x)) all.add(x);
            pending = new Burst(pending.fromMs, t, all, Math.max(pending.onlineBefore, before));
        }
    }

    /**
     * @return a burst whose first logout is at least 30 s old (once), or null.
     */
    public synchronized Burst due(long now) {
        if (pending == null || now - pending.fromMs < SETTLE_MS) return null;
        Burst b = pending;
        pending = null;
        lastReportMs = b.toMs;
        recent.clear();
        return b;
    }
}
