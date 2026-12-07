package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonObject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Crash spike: clearly more incidents in the last hour than normal. Normal = the hourly average of the 7 days before
 * that hour. A spike needs at least minIncidents in the hour and at least factor times the normal rate.
 */
public final class CrashSpike {
    private CrashSpike() {
    }

    /**
     * The spike as {lastHour, normalPerHour, factor, players, serverCrashes}, or null when there is none.
     */
    public static JsonObject check(List<IncidentView> views, long nowMs, int minIncidents, double factor) {
        long hour = 3_600_000L, from = nowMs - hour, baseFrom = from - 7 * 24 * hour;
        int last = 0, base = 0, server = 0;
        Set<String> players = new HashSet<>();
        long oldest = Long.MAX_VALUE;
        for (IncidentView v : views) {
            oldest = Math.min(oldest, v.timeMs());
            if (v.timeMs() >= from && v.timeMs() <= nowMs) {
                last++;
                if ("server".equals(v.category())) server++;
                if (v.name() != null && !v.name().isEmpty()) players.add(v.name());
            } else if (v.timeMs() >= baseFrom && v.timeMs() < from) base++;
        }
        // with less than 7 days of history, average over the hours there are (at least one day)
        double hours = Math.max(24, Math.min(7 * 24, (from - Math.min(oldest, from)) / (double) hour));
        double normal = base / hours;
        if (last < minIncidents || last < factor * Math.max(normal, 0.01)) return null;
        JsonObject o = new JsonObject();
        o.addProperty("lastHour", last);
        o.addProperty("normalPerHour", Math.round(normal * 100) / 100.0);
        o.addProperty("factor", normal > 0 ? Math.round(last / normal * 10) / 10.0 : -1);
        o.addProperty("players", players.size());
        o.addProperty("serverCrashes", server);
        o.addProperty("atMs", nowMs);
        return o;
    }
}
