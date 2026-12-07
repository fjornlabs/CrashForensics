package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SeverityRater;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * The automatic incident severity, the same for the panel and Discord: alert severity per chunk (from the suspects
 * report), the player's incidents within 48 hours, and the analysis rank. Built once per use.
 */
public final class IncidentRating {
    public static final long REPEAT_WINDOW_MS = 48L * 3600 * 1000;
    private final ToIntFunction<String> analysisRank;
    private final Map<String, String> alertByChunk = new HashMap<>();
    private final JsonElement suspects;

    public JsonElement suspects() {
        return suspects;
    }

    private final List<IncidentView> views;

    /**
     * suspects: the suspects report (alert severities are written into it, as the panel shows them).
     */
    public IncidentRating(JsonElement suspects, List<IncidentView> views, ToIntFunction<String> analysisRank) {
        this.analysisRank = analysisRank;
        this.views = views;
        this.suspects = suspects;
        if (!(suspects instanceof JsonObject so)) return;
        String[] sev = {"low", "medium", "high", "critical"};
        for (String kind : new String[]{"chunkPeaks", "repeatSpots"}) {
            boolean repeat = kind.equals("repeatSpots");
            if (!(so.get(kind) instanceof JsonArray arr)) continue;
            for (JsonElement e : arr) {
                if (!(e instanceof JsonObject p) || !p.has("dim") || !p.has("cx") || !p.has("cz")) continue;
                int count = p.has(repeat ? "incidents" : "players") ? p.get(repeat ? "incidents" : "players").getAsInt() : 0;
                boolean popular = p.has("popularArea") && p.get("popularArea").getAsBoolean();
                int reports = p.has("crashReports") ? p.get("crashReports").getAsInt() : 0;
                String s = repeat ? SeverityRater.alertSeverity(count, true, popular)
                        : SeverityRater.chunkAlertSeverity(count, popular, reports, p.has("fromCrashReports") && p.get("fromCrashReports").getAsBoolean());
                p.addProperty("sev", s);   // the panel shows the same rating
                String key = p.get("dim").getAsString() + ":" + p.get("cx").getAsInt() + ":" + p.get("cz").getAsInt();
                String old = alertByChunk.get(key);
                if (old == null || Arrays.asList(sev).indexOf(s) > Arrays.asList(sev).indexOf(old))
                    alertByChunk.put(key, s);
            }
        }
    }

    public SeverityRater.Rating rate(IncidentView v) {
        String best = "";
        String[] order = {"", "low", "medium", "high", "critical"};
        var trail = v.chunksSent();
        int from = Math.max(0, trail.size() - 30);
        for (int i = from; i < trail.size(); i++) {
            var c = trail.get(i);
            String s = alertByChunk.get(c.dim() + ":" + c.cx() + ":" + c.cz());
            if (s != null && Arrays.asList(order).indexOf(s) > Arrays.asList(order).indexOf(best)) best = s;
        }
        if (v.lastDim() != null) {
            String s = alertByChunk.get(v.lastDim() + ":" + v.lastCx() + ":" + v.lastCz());
            if (s != null && Arrays.asList(order).indexOf(s) > Arrays.asList(order).indexOf(best)) best = s;
        }
        int same = 0;
        // incidents without a player (server crashes) are not one "player" with many incidents
        boolean hasPlayer = v.name() != null && !v.name().isEmpty();
        if (hasPlayer) for (IncidentView o : views)
            if (o.playerKey().equals(v.playerKey()) && Math.abs(o.timeMs() - v.timeMs()) <= REPEAT_WINDOW_MS) same++;
        return SeverityRater.rate(new SeverityRater.Input(v.category(), best, analysisRank.applyAsInt(v.id()), same, v.phase()));
    }
}
