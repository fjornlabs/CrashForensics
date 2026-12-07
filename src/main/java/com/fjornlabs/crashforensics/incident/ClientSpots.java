package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Places named by attached crash reports: "-- Block entity being ticked --" (with its Block location) and "-- Entity being
 * ticked --" (with its exact location), in the dimension from "Level dimension:". These are exact positions, so they are
 * stronger evidence than the position trail; they are merged into the chunk alerts. Crash reports without a dimension
 * are skipped (the chunk would be ambiguous). The text comes from players' games: only numbers and short ids are kept.
 */
public final class ClientSpots {
    private static final int MAX_SPOTS = 100, MAX_TEXT = 600_000;
    private static final Pattern BLOCK_ENTITY = Pattern.compile(
            "^-- Block entity being (ticked|rendered) --\\n(?:[^\\n]*\\n){0,8}?\\s*Name: ([^\\n]{1,200})\\n(?:[^\\n]*\\n){0,6}?\\s*Block location: World: \\((-?\\d{1,8}),\\s*(-?\\d{1,4}),\\s*(-?\\d{1,8})\\)", Pattern.MULTILINE);
    private static final Pattern ENTITY = Pattern.compile(
            "^-- Entity being (ticked|rendered) --\\n(?:[^\\n]*\\n){0,12}?\\s*Entity Type: ([^\\n]{1,200})\\n(?:[^\\n]*\\n){0,12}?\\s*Entity's Exact location: (-?\\d{1,8})(?:\\.\\d+)?, (-?\\d{1,4})(?:\\.\\d+)?, (-?\\d{1,8})(?:\\.\\d+)?", Pattern.MULTILINE);
    private static final Pattern DIM = Pattern.compile("Level dimension: ([a-z0-9_.-]{1,40}:[a-z0-9_./-]{1,60})");
    private static final Pattern TYPE = Pattern.compile("[a-z0-9_.-]{1,40}:[a-z0-9_./-]{1,80}");

    private ClientSpots() {
    }

    private static final class Spot {
        final String dim, kind;
        final int x, y, z;
        final Set<String> incidents = new LinkedHashSet<>(), players = new LinkedHashSet<>();
        final Map<String, Integer> types = new LinkedHashMap<>();
        long lastMs;

        Spot(String dim, String kind, int x, int y, int z) {
            this.dim = dim;
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    /**
     * One entry per chunk: {dim, cx, cz, blockX, blockY, blockZ, reports, players, playerNames, incidents, types:[{type, kind, count}]}.
     */
    public static JsonArray compute(IncidentStore store, List<IncidentView> views, int windowDays, long nowMs) {
        long from = nowMs - windowDays * 86_400_000L;
        Map<String, Spot> spots = new LinkedHashMap<>();
        for (IncidentView v : views) {
            if (v.timeMs() < from || !store.exists(v.id())) continue;
            for (JsonElement e : store.readAnalysis(v.id())) {
                if (!(e instanceof JsonObject a) || !(a.get("report") instanceof JsonObject rep) || !a.has("file"))
                    continue;
                if (!"crash-report".equals(rep.has("type") ? rep.get("type").getAsString() : "")) continue;
                for (Hit h : hits(store, v.id(), a.get("file").getAsString())) add(spots, h, v);
            }
        }
        JsonArray out = new JsonArray();
        for (Spot s : spots.values()) {
            if (out.size() >= MAX_SPOTS) break;
            JsonObject o = new JsonObject();
            o.addProperty("dim", s.dim);
            o.addProperty("cx", Math.floorDiv(s.x, 16));
            o.addProperty("cz", Math.floorDiv(s.z, 16));
            o.addProperty("blockX", s.x);
            o.addProperty("blockY", s.y);
            o.addProperty("blockZ", s.z);
            o.addProperty("reports", s.incidents.size());
            o.addProperty("players", s.players.size());
            JsonArray names = new JsonArray();
            s.players.stream().limit(8).forEach(names::add);
            o.add("playerNames", names);
            JsonArray ids = new JsonArray();
            s.incidents.stream().limit(10).forEach(ids::add);
            o.add("incidentIds", ids);
            JsonArray types = new JsonArray();
            s.types.forEach((t, n) -> {
                JsonObject x = new JsonObject();
                x.addProperty("type", t);
                x.addProperty("kind", s.kind);
                x.addProperty("count", n);
                types.add(x);
            });
            o.add("types", types);
            o.addProperty("lastMs", s.lastMs);
            out.add(o);
        }
        return out;
    }

    /**
     * One place named in one crash report.
     */
    private record Hit(String dim, String kind, String type, int x, int y, int z) {
    }

    /**
     * Parsed places per crash report (incident|file|size), so a refresh does not re-read unchanged reports. Bounded.
     */
    private static final Map<String, List<Hit>> CACHE = new ConcurrentHashMap<>();

    private static List<Hit> hits(IncidentStore store, String id, String file) {
        long size = store.logs(id).stream().filter(l -> l.file().equals(file)).mapToLong(IncidentStore.LogInfo::chars).findFirst().orElse(-1);
        String key = id + "|" + file + "|" + size;
        List<Hit> c = CACHE.get(key);
        if (c != null) return c;
        List<Hit> out = new ArrayList<>();
        String text = store.readLog(id, file);
        if (text != null) {
            if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
            text = text.replace("\r\n", "\n");
            Matcher dm = DIM.matcher(text);
            if (dm.find()) {
                parse(out, BLOCK_ENTITY.matcher(text), dm.group(1), "block entity");
                parse(out, ENTITY.matcher(text), dm.group(1), "entity");
            }
        }
        if (CACHE.size() > 2000) CACHE.clear();
        CACHE.put(key, List.copyOf(out));
        return out;
    }

    private static void parse(List<Hit> out, Matcher m, String dim, String kind) {
        while (m.find() && out.size() < 20) {
            String type = m.group(2).split(" // ", 2)[0].strip();
            Matcher tm = TYPE.matcher(type.toLowerCase());
            type = tm.find() ? tm.group() : "unknown";
            try {
                out.add(new Hit(dim, kind, type, Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5))));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private static void add(Map<String, Spot> spots, Hit h, IncidentView v) {
        String key = h.dim() + ":" + Math.floorDiv(h.x(), 16) + ":" + Math.floorDiv(h.z(), 16);
        if (!spots.containsKey(key) && spots.size() >= MAX_SPOTS) return;
        Spot s = spots.computeIfAbsent(key, k -> new Spot(h.dim(), h.kind(), h.x(), h.y(), h.z()));
        boolean newIncident = s.incidents.add(v.id());
        if (v.name() != null && !v.name().isEmpty()) s.players.add(v.name());
        if (newIncident) s.types.merge(h.type(), 1, Integer::sum);
        s.lastMs = Math.max(s.lastMs, v.timeMs());
    }
}
