package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Mod alerts, next to the chunk alerts: mods that keep coming up in crashes. Two kinds, each keyed "kind:modid":
 * <ul>
 *   <li>"blamed": the analyzer named the mod as cause (a probable-cause or knock-on finding with a mod value) in at least
 *       minCount different incidents;</li>
 *   <li>"diff": the mod is missing on, or a different version on, the clients of at least minCount different players who
 *       had an incident (from their latest mod-list upload). Extra client-only mods are left out: they are normal.</li>
 * </ul>
 * Only incidents inside the window count. Reads analysis.json files (size-capped); never touches the game. No Minecraft classes.
 */
public final class ModSuspects {
    private static final long MAX_ANALYSIS_BYTES = 4_000_000;
    private static final int MAX_ALERTS = 50, MAX_IDS = 10, MAX_NAMES = 8, MAX_REASONS = 5;
    private static final Pattern MOD_ID = Pattern.compile("[a-z][a-z0-9_.-]{1,63}");
    /** Finding values that name the mod at fault, in order of preference. */
    private static final String[] BLAME_KEYS = {"mod", "by"};

    private ModSuspects() {}

    private static final class Agg {
        final String kind, mod;
        final Set<String> incidents = new LinkedHashSet<>(), players = new LinkedHashSet<>();
        final Map<String, Integer> reasons = new LinkedHashMap<>();
        boolean critical, missing;
        int missingPlayers, versionPlayers;
        final Set<String> versions = new LinkedHashSet<>();
        long lastMs;
        Agg(String kind, String mod) { this.kind = kind; this.mod = mod; }
    }

    /** @param views incidents, any order; @param mods may be null (no diff alerts then) */
    public static JsonArray compute(Path incidentsDir, List<IncidentView> views, ModInventory mods, int minCount, int windowDays, long nowMs) {
        long from = nowMs - windowDays * 86_400_000L;
        Map<String, Agg> aggs = new LinkedHashMap<>();
        List<IncidentView> recent = views.stream().filter(v -> v.timeMs() >= from).sorted(Comparator.comparingLong(IncidentView::timeMs).reversed()).toList();

        // 1. mods the analyzer blamed
        for (IncidentView v : recent) {
            for (JsonObject f : blameFindings(incidentsDir.resolve(v.id()).resolve("analysis.json"))) {
                String mod = modOf(f);
                if (mod == null) continue;
                Agg a = aggs.computeIfAbsent("blamed:" + mod, k -> new Agg("blamed", mod));
                a.incidents.add(v.id());
                if (v.name() != null && !v.name().isEmpty()) a.players.add(v.name());
                String title = f.has("title") && f.get("title").isJsonPrimitive() ? Text.note(f.get("title").getAsString(), 120) : "";
                if (!title.isEmpty()) a.reasons.merge(title, 1, Integer::sum);
                if (f.has("severity") && "critical".equals(f.get("severity").getAsString())) a.critical = true;
                a.lastMs = Math.max(a.lastMs, v.timeMs());
            }
        }

        // 2. mod differences that several affected players share
        if (mods != null) {
            Map<String, IncidentView> byPlayer = new LinkedHashMap<>();
            Map<String, List<String>> idsByPlayer = new LinkedHashMap<>();
            for (IncidentView v : recent) {
                if (v.name() == null || v.name().isEmpty()) continue;
                String k = v.name().toLowerCase();
                byPlayer.putIfAbsent(k, v);
                idsByPlayer.computeIfAbsent(k, x -> new ArrayList<>()).add(v.id());
            }
            for (var e : byPlayer.entrySet()) {
                IncidentView v = e.getValue();
                JsonObject d = mods.diffFor(v.name(), v.uuid(), nowMs);
                if (d == null) continue;
                for (JsonElement m : arr(d, "onlyOnServer")) {
                    String mod = m.getAsString().split(" ", 2)[0];
                    if (!MOD_ID.matcher(mod).matches()) continue;
                    Agg a = diffAgg(aggs, mod, v, idsByPlayer.get(e.getKey()));
                    a.missing = true; a.missingPlayers++;
                }
                for (JsonElement m : arr(d, "differentVersion")) {
                    if (!(m instanceof JsonObject o) || !o.has("id")) continue;
                    String mod = o.get("id").getAsString();
                    if (!MOD_ID.matcher(mod).matches()) continue;
                    Agg a = diffAgg(aggs, mod, v, idsByPlayer.get(e.getKey()));
                    a.versionPlayers++;
                    if (a.versions.size() < MAX_REASONS) a.versions.add("client " + Text.note(str(o, "client"), 40) + " / server " + Text.note(str(o, "server"), 40));
                }
            }
        }

        List<JsonObject> out = new ArrayList<>();
        for (var e : aggs.entrySet()) {
            Agg a = e.getValue();
            int count = a.kind.equals("blamed") ? a.incidents.size() : a.players.size();
            if (count < minCount) continue;
            JsonObject o = new JsonObject();
            o.addProperty("key", e.getKey());
            o.addProperty("kind", a.kind);
            o.addProperty("mod", a.mod);
            o.addProperty("count", count);
            o.addProperty("incidentCount", a.incidents.size());
            o.addProperty("lastMs", a.lastMs);
            o.addProperty("sev", severity(a, count, minCount));
            o.add("incidents", strings(a.incidents, MAX_IDS));
            o.add("playerNames", strings(a.players, MAX_NAMES));
            if (a.kind.equals("blamed")) {
                JsonArray rs = new JsonArray();
                a.reasons.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(MAX_REASONS).forEach(r -> {
                    JsonObject x = new JsonObject(); x.addProperty("title", r.getKey()); x.addProperty("count", r.getValue()); rs.add(x);
                });
                o.add("reasons", rs);
            } else {
                o.addProperty("missingPlayers", a.missingPlayers);
                o.addProperty("versionPlayers", a.versionPlayers);
                o.add("versions", strings(a.versions, MAX_REASONS));
            }
            out.add(o);
        }
        out.sort(Comparator.comparingInt((JsonObject o) -> sevRank(o.get("sev").getAsString())).thenComparing(o -> -o.get("count").getAsInt()));
        JsonArray a = new JsonArray();
        for (JsonObject o : out.subList(0, Math.min(MAX_ALERTS, out.size()))) a.add(o);
        return a;
    }

    private static Agg diffAgg(Map<String, Agg> aggs, String mod, IncidentView v, List<String> ids) {
        Agg a = aggs.computeIfAbsent("diff:" + mod, k -> new Agg("diff", mod));
        a.players.add(v.name());
        if (ids != null) a.incidents.addAll(ids);
        a.lastMs = Math.max(a.lastMs, v.timeMs());
        return a;
    }

    /** Blamed: critical finding or twice the threshold = high, else medium. Diff: missing mods medium, version-only low; twice the threshold one step up. */
    private static String severity(Agg a, int count, int min) {
        boolean many = count >= 2 * Math.max(1, min);
        if (a.kind.equals("blamed")) return a.critical || many ? "high" : "medium";
        if (a.missing) return many ? "high" : "medium";
        return many ? "medium" : "low";
    }

    private static int sevRank(String s) {
        return switch (s) { case "critical" -> 0; case "high" -> 1; case "medium" -> 2; default -> 3; };
    }

    /** Probable-cause and knock-on findings of every log in one analysis.json. Info findings do not blame anyone. */
    private static List<JsonObject> blameFindings(Path f) {
        List<JsonObject> out = new ArrayList<>();
        try {
            if (!Files.isRegularFile(f) || Files.size(f) > MAX_ANALYSIS_BYTES) return out;
            if (!(JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)) instanceof JsonArray all)) return out;
            for (JsonElement e : all) {
                if (!(e instanceof JsonObject entry) || !(entry.get("report") instanceof JsonObject rep)) continue;
                for (String part : new String[] {"root", "fallout"})
                    for (JsonElement x : arr(rep, part)) if (x instanceof JsonObject o) out.add(o);
            }
        } catch (IOException | RuntimeException ignored) { }
        return out;
    }

    /** The mod a finding names as being at fault, or null. Also used for fix targets. */
    static String modOf(JsonObject finding) {
        if (!(finding.get("values") instanceof JsonObject vals)) return null;
        for (String k : BLAME_KEYS) {
            if (vals.get(k) == null || !vals.get(k).isJsonPrimitive()) continue;
            String m = vals.get(k).getAsString().strip().toLowerCase();
            if (MOD_ID.matcher(m).matches()) return m;
        }
        return null;
    }

    private static JsonArray arr(JsonObject o, String k) { return o.get(k) instanceof JsonArray a ? a : new JsonArray(); }

    private static String str(JsonObject o, String k) { return o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "?"; }

    private static JsonArray strings(Set<String> s, int max) {
        JsonArray a = new JsonArray();
        for (String x : s) { if (a.size() >= max) break; a.add(x); }
        return a;
    }
}
