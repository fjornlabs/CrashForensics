package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The summary of a period (7 days for the weekly digest, 1 for the daily one) for the panel and Discord: incidents compared
 * with the period before, what caused them, which mods were blamed, who was hit, health events, mod and config changes,
 * alerts and what is still open. Only reads; built on demand.
 */
public final class WeeklyDigest {
    private WeeklyDigest() {
    }

    private static final Map<String, String> HEALTH = Map.ofEntries(
            Map.entry("tps", "TPS drop"), Map.entry("memory-spike", "Memory spike"), Map.entry("memory-full", "Memory nearly full"),
            Map.entry("memory-climb", "Memory keeps climbing"), Map.entry("entities", "Entity build-up"), Map.entry("mass-disconnect", "Mass disconnect"),
            Map.entry("disk-low", "Disk space low"), Map.entry("disk-filling", "Disk filling up"), Map.entry("world-growth", "World folder growing fast"),
            Map.entry("slow-start", "Slow server start"),
            Map.entry("cpu-high", "Server using all the CPU"), Map.entry("gc-pressure", "Memory clean-up (GC) pauses"), Map.entry("tick-spikes", "Server stuttering"), Map.entry("lag", "Lag spike"));

    /**
     * @param modChanges    ModHistory.json(...), newest first (may be null)
     * @param configChanges ConfigHistory.json(...), newest first (may be null)
     * @param suspects      the alerts report (may be null)
     */
    public static JsonObject build(List<IncidentView> views, IncidentService svc, JsonArray modChanges, JsonArray configChanges,
                                   JsonElement suspects, String healthLine, int days, long nowMs) {
        long len = days * 86_400_000L, from = nowMs - len, prevFrom = from - len;
        int total = 0, reports = 0, prev = 0, server = 0, prevServer = 0, openFromPeriod = 0, resolvedFromPeriod = 0, openNow = 0;
        Map<String, Integer> byKind = new LinkedHashMap<>(), players = new LinkedHashMap<>();
        JsonArray health = new JsonArray();
        List<String> inPeriod = new ArrayList<>();
        for (IncidentView v : views) {
            String st = svc.status(v.id());
            boolean open = !(st.equals("resolved") || st.equals("false_positive"));
            if (open) openNow++;
            if ("report".equals(v.category())) {
                if (v.timeMs() >= from && v.timeMs() <= nowMs) reports++;
                continue;
            }   // counted on their own
            if (v.timeMs() >= prevFrom && v.timeMs() < from) {
                prev++;
                if ("server".equals(v.category())) prevServer++;
            }
            if (v.timeMs() < from || v.timeMs() > nowMs) continue;
            total++;
            inPeriod.add(v.id());
            byKind.merge(v.category() == null ? "other" : v.category(), 1, Integer::sum);
            if ("server".equals(v.category())) server++;
            if (v.name() != null && !v.name().isEmpty()) players.merge(v.name(), 1, Integer::sum);
            if (open) openFromPeriod++;
            else resolvedFromPeriod++;
            if (("health".equals(v.category()) || "lag".equals(v.category())) && health.size() < 10) {
                JsonObject h = new JsonObject();
                h.addProperty("id", v.id());
                h.addProperty("timeMs", v.timeMs());
                h.addProperty("title", HEALTH.getOrDefault("lag".equals(v.category()) ? "lag" : v.phase(), "Server health"));
                health.add(h);
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("days", days);
        o.addProperty("fromMs", from);
        o.addProperty("toMs", nowMs);
        o.addProperty("incidents", total);
        o.addProperty("reports", reports);
        o.addProperty("previousIncidents", prev);
        o.addProperty("serverCrashes", server);
        o.addProperty("previousServerCrashes", prevServer);
        JsonObject k = new JsonObject();
        byKind.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).forEach(e -> k.addProperty(e.getKey(), e.getValue()));
        o.add("byKind", k);
        o.addProperty("openFromPeriod", openFromPeriod);
        o.addProperty("resolvedFromPeriod", resolvedFromPeriod);
        o.addProperty("openNow", openNow);

        JsonObject causes = svc.causeCounts(inPeriod);
        o.add("topCauses", causes.getAsJsonArray("rules"));
        o.add("topMods", causes.getAsJsonArray("mods"));
        o.add("topPlayers", top(players, 5, "name"));
        o.add("health", health);

        JsonArray mods = new JsonArray();
        if (modChanges != null) for (JsonElement e : modChanges) {
            JsonObject m = e.getAsJsonObject();
            if (m.get("atMs").getAsLong() < from) break;
            JsonObject x = new JsonObject();
            x.addProperty("atMs", m.get("atMs").getAsLong());
            JsonArray names = new JsonArray();
            for (JsonElement c : m.getAsJsonArray("changes")) {
                JsonObject ch = c.getAsJsonObject();
                if (names.size() >= 10) break;
                String kind = ch.get("kind").getAsString(), mod = ch.get("mod").getAsString();
                names.add(kind.equals("updated") ? mod + " " + ch.get("from").getAsString() + " → " + ch.get("to").getAsString() : (kind.equals("added") ? "+ " : "− ") + mod);
            }
            x.add("changes", names);
            x.addProperty("count", m.getAsJsonArray("changes").size());
            if (m.get("before") instanceof JsonObject b) x.add("before", b);
            if (m.get("after") instanceof JsonObject a) x.add("after", a);
            mods.add(x);
        }
        o.add("modChanges", mods);
        JsonArray configs = new JsonArray();
        if (configChanges != null) for (JsonElement e : configChanges) {
            JsonObject m = e.getAsJsonObject();
            if (m.get("atMs").getAsLong() < from) break;
            JsonObject x = new JsonObject();
            x.addProperty("atMs", m.get("atMs").getAsLong());
            JsonArray files = new JsonArray();
            for (JsonElement c : m.getAsJsonArray("changes")) {
                if (files.size() >= 10) break;
                files.add(c.getAsJsonObject().get("file").getAsString());
            }
            x.add("files", files);
            x.addProperty("count", m.getAsJsonArray("changes").size());
            configs.add(x);
        }
        o.add("configChanges", configs);

        JsonArray alerts = new JsonArray();
        if (suspects instanceof JsonObject su) {
            if (su.get("chunkPeaks") instanceof JsonArray pk) for (JsonElement e : pk) {
                if (alerts.size() >= 3) break;
                JsonObject p = e.getAsJsonObject();
                alerts.add("Chunk " + p.get("cx").getAsInt() + ", " + p.get("cz").getAsInt() + " (" + p.get("players").getAsInt() + " players)");
            }
            if (su.get("modSuspects") instanceof JsonArray ms) for (JsonElement e : ms) {
                if (alerts.size() >= 6) break;
                alerts.add("Mod " + e.getAsJsonObject().get("mod").getAsString());
            }
            if (su.get("systemAlerts") instanceof JsonArray sa) for (JsonElement e : sa) {
                if (alerts.size() >= 8) break;
                JsonObject s = e.getAsJsonObject();
                if (s.has("group"))
                    alerts.add("Players' systems: " + s.get("group").getAsString() + " (" + s.get("incidents").getAsInt() + " incidents)");
            }
            if (su.get("spike") instanceof JsonObject sp && sp.has("lastHour"))
                alerts.add("Crash spike: " + sp.get("lastHour").getAsInt() + " incidents in the last hour");
        }
        o.add("alerts", alerts);
        o.addProperty("fixesUsed", svc.fixUsesSince(from));
        if (healthLine != null) o.addProperty("healthLine", healthLine);
        return o;
    }

    private static JsonArray top(Map<String, Integer> m, int n, String key) {
        JsonArray a = new JsonArray();
        m.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(n).forEach(e -> {
            JsonObject j = new JsonObject();
            j.addProperty(key, e.getKey());
            j.addProperty("count", e.getValue());
            a.add(j);
        });
        return a;
    }
}
