package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds places and block entity types that recur across DIFFERENT players' final moments.
 * Pure Java, no Minecraft types. Output is plain evidence (counts and a relative score), never a "confidence %".
 *
 * Chunks: each incident votes for the chunks around where the player last was (weight 1, 1/2, 1/3 by ring)
 * and for chunks sent shortly before the disconnect (excluding the join burst). A player counts once per chunk.
 * Controls (anonymous periodic samples) tell us which areas are simply popular, and which block entity types
 * are present around everybody. With controls, chunks are ranked by players beyond what chance predicts.
 */
public final class Correlator {
    public record Params(int minPlayers, int windowDays, long joinBurstMs, long recentWindowMs,
                         int nearRadius, int maxPeaks, int minControls) {
        public static Params defaults() {
            return new Params(2, 30, 15_000, 60_000, 2, 10, 20);
        }

        public Params with(int minPlayers, int windowDays) {
            return new Params(minPlayers, windowDays, joinBurstMs, recentWindowMs, nearRadius, maxPeaks, minControls);
        }
    }

    private record CK(String dim, int cx, int cz) {
        String sortKey() { return dim + "|" + cx + "|" + cz; }
    }

    private static final class Agg {
        final Map<String, Double> bestByPlayer = new HashMap<>();
        final Map<String, Integer> incByPlayer = new HashMap<>();
        final Set<String> names = new LinkedHashSet<>();
        final Map<String, Integer> types = new HashMap<>();
        long lastSeen;

        int players() { return bestByPlayer.size(); }

        double score() { return bestByPlayer.values().stream().mapToDouble(Double::doubleValue).sum(); }

        int maxIncidentsOnePlayer() { return incByPlayer.values().stream().mapToInt(Integer::intValue).max().orElse(0); }
    }

    private Correlator() {}

    public static JsonObject analyze(List<IncidentView> all, List<JsonObject> controls, Params p, long nowMs, int unreadable) {
        long windowMs = p.windowDays() * 86_400_000L;
        Map<CK, Agg> aggs = new HashMap<>();
        Set<String> chunkPlayers = new HashSet<>();
        List<IncidentView> inWindow = new ArrayList<>();
        int outside = 0;
        int noTrail = 0;

        for (IncidentView v : all) {
            if (nowMs - v.timeMs() > windowMs) {
                outside++;
                continue;
            }
            inWindow.add(v);
            if (v.lastDim() == null) {
                noTrail++;
                continue;
            }
            chunkPlayers.add(v.playerKey());
            double catW = ("abrupt".equals(v.category()) || "exception".equals(v.category())) ? 1.0 : 0.5;

            Map<CK, Double> ev = new HashMap<>();
            int r = p.nearRadius();
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    ev.merge(new CK(v.lastDim(), v.lastCx() + dx, v.lastCz() + dz), 1.0 / (1 + Math.max(Math.abs(dx), Math.abs(dz))), Math::max);
                }
            }
            for (IncidentView.ChunkSent s : v.chunksSent()) {
                if (s.agoMs() < 0 || s.agoMs() > p.recentWindowMs()) continue;
                if (v.sessionMs() - s.agoMs() <= p.joinBurstMs()) continue; // join burst: the view-distance rim, not a hint
                ev.merge(new CK(s.dim(), s.cx(), s.cz()), 0.8 * Math.exp(-s.agoMs() / 20_000.0), Math::max);
            }
            for (Map.Entry<CK, Double> e : ev.entrySet()) {
                Agg a = aggs.computeIfAbsent(e.getKey(), k -> new Agg());
                String pk = v.playerKey();
                a.bestByPlayer.merge(pk, catW * e.getValue(), Math::max);
                a.incByPlayer.merge(pk, 1, Integer::sum);
                a.names.add(v.name());
                a.lastSeen = Math.max(a.lastSeen, v.timeMs());
            }
        }
        // attach block entity types seen in each chunk by the census
        for (IncidentView v : inWindow) {
            if (v.censusDim() == null) continue;
            for (IncidentView.CensusChunk c : v.censusChunks()) {
                Agg a = aggs.get(new CK(v.censusDim(), c.cx(), c.cz()));
                if (a == null) continue;
                for (Map.Entry<String, Integer> t : c.types().entrySet()) a.types.merge(t.getKey(), t.getValue(), Math::max);
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("schema", 1);
        out.addProperty("generatedAt", Instant.ofEpochMilli(nowMs).toString());

        JsonObject summary = new JsonObject();
        summary.addProperty("incidentsInWindow", inWindow.size());
        summary.addProperty("incidentsOutsideWindow", outside);
        summary.addProperty("incidentsWithoutTrail", noTrail);
        summary.addProperty("unreadableFiles", unreadable);
        summary.addProperty("playersWithTrail", chunkPlayers.size());
        summary.addProperty("controlSamples", controls.size());
        summary.addProperty("windowDays", p.windowDays());
        out.add("summary", summary);

        boolean baselineOk = controls.size() >= p.minControls();
        out.add("chunkPeaks", chunkPeaks(aggs, controls, p, baselineOk, false, chunkPlayers.size()));
        out.add("repeatSpots", chunkPeaks(aggs, controls, p, baselineOk, true, chunkPlayers.size()));
        out.add("blockEntityTypes", typeRows(inWindow, controls, p, baselineOk));

        JsonArray notes = new JsonArray();
        if (chunkPlayers.size() < 3) notes.add("Fewer than 3 different players have usable trails; treat every ranking as weak.");
        if (!baselineOk) notes.add("Only " + controls.size() + " control samples (need " + p.minControls() + "); block entity lift is not computed and popular areas cannot be flagged.");
        notes.add("Timeouts and 'other' disconnects count half as much as abrupt/exception ones: they can also be server stalls or kicks.");
        notes.add("A hit means different players' last moments overlap here. It does not prove this place caused anything; check the block entities listed and look at the area as staff.");
        out.add("notes", notes);
        return out;
    }

    private static JsonArray chunkPeaks(Map<CK, Agg> aggs, List<JsonObject> controls, Params p, boolean baselineOk,
                                        boolean repeat, int playersWithTrail) {
        record Peak(CK k, Agg a, double share, double expected, double excess) {}
        List<Peak> peaks = new ArrayList<>();
        for (Map.Entry<CK, Agg> e : aggs.entrySet()) {
            Agg a = e.getValue();
            boolean qualifies = repeat ? (a.players() == 1 && a.maxIncidentsOnePlayer() >= 3) : a.players() >= p.minPlayers();
            if (!qualifies || !isPeak(e.getKey(), a, aggs)) continue;
            double share = 0;
            if (baselineOk) {
                int near = 0;
                for (JsonObject c : controls) {
                    if (c.get("dim") == null || !e.getKey().dim().equals(c.get("dim").getAsString())) continue;
                    if (Math.abs(c.get("cx").getAsInt() - e.getKey().cx()) <= p.nearRadius()
                            && Math.abs(c.get("cz").getAsInt() - e.getKey().cz()) <= p.nearRadius()) near++;
                }
                share = (double) near / controls.size();
            }
            // How many of the players would we expect here by chance, given where players normally are?
            double expected = share * playersWithTrail;
            peaks.add(new Peak(e.getKey(), a, share, expected, a.players() - expected));
        }
        peaks.sort((x, y) -> {
            int c;
            if (repeat) {
                c = Integer.compare(y.a().maxIncidentsOnePlayer(), x.a().maxIncidentsOnePlayer());
            } else {
                c = baselineOk ? Double.compare(y.excess(), x.excess()) : 0;
                if (c == 0) c = Integer.compare(y.a().players(), x.a().players());
                if (c == 0) c = Double.compare(y.a().score(), x.a().score());
            }
            return c != 0 ? c : x.k().sortKey().compareTo(y.k().sortKey());
        });

        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(peaks.size(), p.maxPeaks()); i++) {
            CK k = peaks.get(i).k();
            Agg a = peaks.get(i).a();
            JsonObject j = new JsonObject();
            j.addProperty("dim", k.dim());
            j.addProperty("cx", k.cx());
            j.addProperty("cz", k.cz());
            j.addProperty("blockX", k.cx() * 16 + 8);
            j.addProperty("blockZ", k.cz() * 16 + 8);
            j.addProperty("players", a.players());
            j.addProperty("incidents", a.incByPlayer.values().stream().mapToInt(Integer::intValue).sum());
            j.addProperty("score", Math.round(a.score() * 100) / 100.0);
            j.addProperty("lastSeen", Instant.ofEpochMilli(a.lastSeen).toString());
            JsonArray names = new JsonArray();
            for (String n : a.names) names.add(n);
            j.add("playerNames", names);
            j.addProperty("plotLike", Math.abs(k.cx()) > 500_000 || Math.abs(k.cz()) > 500_000);
            if (baselineOk) {
                j.addProperty("controlShare", Math.round(peaks.get(i).share() * 1000) / 1000.0);
                j.addProperty("expectedPlayers", Math.round(peaks.get(i).expected() * 10) / 10.0);
                j.addProperty("excessPlayers", Math.round(peaks.get(i).excess() * 10) / 10.0);
                j.addProperty("popularArea", peaks.get(i).share() >= 0.10);
            }
            JsonArray types = new JsonArray();
            a.types.entrySet().stream()
                    .sorted((x, y) -> Integer.compare(y.getValue(), x.getValue()))
                    .limit(8)
                    .forEach(en -> {
                        JsonObject t = new JsonObject();
                        t.addProperty("type", en.getKey());
                        t.addProperty("count", en.getValue());
                        types.add(t);
                    });
            j.add("blockEntitiesHere", types);
            arr.add(j);
        }
        return arr;
    }

    /** A chunk is a peak if none of its 8 neighbours is "better" (more players, then higher score, then sort key). */
    private static boolean isPeak(CK k, Agg a, Map<CK, Agg> aggs) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                CK nk = new CK(k.dim(), k.cx() + dx, k.cz() + dz);
                Agg n = aggs.get(nk);
                if (n == null) continue;
                if (n.players() != a.players()) {
                    if (n.players() > a.players()) return false;
                    continue;
                }
                double ns = Math.round(n.score() * 100) / 100.0;
                double as = Math.round(a.score() * 100) / 100.0;
                if (ns != as) {
                    if (ns > as) return false;
                    continue;
                }
                if (nk.sortKey().compareTo(k.sortKey()) < 0) return false;
            }
        }
        return true;
    }

    private static JsonArray typeRows(List<IncidentView> inWindow, List<JsonObject> controls, Params p, boolean baselineOk) {
        Map<String, Set<String>> playersByType = new HashMap<>();
        Map<String, Integer> incidentsByType = new HashMap<>();
        Map<String, Long> countSum = new HashMap<>();
        Set<String> allPlayers = new HashSet<>();
        for (IncidentView v : inWindow) {
            if (v.censusTypes().isEmpty()) continue;
            allPlayers.add(v.playerKey());
            for (Map.Entry<String, Integer> t : v.censusTypes().entrySet()) {
                playersByType.computeIfAbsent(t.getKey(), k -> new HashSet<>()).add(v.playerKey());
                incidentsByType.merge(t.getKey(), 1, Integer::sum);
                countSum.merge(t.getKey(), (long) t.getValue(), Long::sum);
            }
        }
        Map<String, Integer> controlHas = new HashMap<>();
        for (JsonObject c : controls) {
            if (!(c.get("types") instanceof JsonObject tj)) continue;
            for (String t : tj.keySet()) controlHas.merge(t, 1, Integer::sum);
        }

        record Row(String type, int players, int incidents, double avg, int ctl, Double lift) {}
        List<Row> rows = new ArrayList<>();
        int nInc = allPlayers.size();
        for (Map.Entry<String, Set<String>> e : playersByType.entrySet()) {
            int pl = e.getValue().size();
            if (pl < p.minPlayers()) continue;
            int inc = incidentsByType.get(e.getKey());
            int ctl = controlHas.getOrDefault(e.getKey(), 0);
            Double lift = null;
            if (baselineOk) {
                double a = (pl + 0.5) / (nInc + 1.0);
                double b = (ctl + 0.5) / (controls.size() + 1.0);
                lift = a / b;
            }
            rows.add(new Row(e.getKey(), pl, inc, (double) countSum.get(e.getKey()) / inc, ctl, lift));
        }
        rows.sort((x, y) -> {
            if (x.lift() != null && y.lift() != null) {
                int c = Double.compare(y.lift(), x.lift());
                if (c != 0) return c;
            }
            int c = Integer.compare(y.players(), x.players());
            return c != 0 ? c : x.type().compareTo(y.type());
        });
        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(rows.size(), 15); i++) {
            Row r = rows.get(i);
            JsonObject j = new JsonObject();
            j.addProperty("type", r.type());
            j.addProperty("players", r.players());
            j.addProperty("incidents", r.incidents());
            j.addProperty("avgCountNearby", Math.round(r.avg() * 10) / 10.0);
            if (baselineOk) {
                j.addProperty("controlSamplesWithType", r.ctl());
                j.addProperty("lift", Math.round(r.lift() * 10) / 10.0);
            }
            arr.add(j);
        }
        return arr;
    }

    /** Plain-text version for the file manager and the /forensics command. */
    public static String toText(JsonObject r) {
        StringBuilder sb = new StringBuilder();
        JsonObject s = r.getAsJsonObject("summary");
        sb.append("CRASH FORENSICS SUSPECTS (generated ").append(r.get("generatedAt").getAsString()).append(")\n");
        sb.append("Incidents in last ").append(s.get("windowDays").getAsInt()).append(" days: ").append(s.get("incidentsInWindow").getAsInt())
                .append(" (").append(s.get("playersWithTrail").getAsInt()).append(" players with trails, ")
                .append(s.get("incidentsWithoutTrail").getAsInt()).append(" without). Control samples: ")
                .append(s.get("controlSamples").getAsInt()).append("\n\n");
        appendChunks(sb, "AREAS WHERE DIFFERENT PLAYERS' LAST MOMENTS OVERLAP", r.getAsJsonArray("chunkPeaks"));
        appendChunks(sb, "ONE PLAYER, SAME PLACE, 3+ INCIDENTS", r.getAsJsonArray("repeatSpots"));
        sb.append("BLOCK ENTITY TYPES OVER-REPRESENTED NEAR DISCONNECTS\n");
        JsonArray types = r.getAsJsonArray("blockEntityTypes");
        if (types.isEmpty()) sb.append("  (none yet)\n");
        int n = 0;
        for (JsonElement e : types) {
            JsonObject t = e.getAsJsonObject();
            sb.append("  ").append(++n).append(". ").append(t.get("type").getAsString())
                    .append("  players=").append(t.get("players").getAsInt())
                    .append(" avg nearby=").append(t.get("avgCountNearby").getAsDouble());
            if (t.has("lift")) sb.append("  lift=").append(t.get("lift").getAsDouble()).append("x (in ").append(t.get("controlSamplesWithType").getAsInt()).append(" control samples)");
            sb.append("\n");
        }
        sb.append("\nNOTES\n");
        for (JsonElement e : r.getAsJsonArray("notes")) sb.append("  - ").append(e.getAsString()).append("\n");
        return sb.toString();
    }

    private static void appendChunks(StringBuilder sb, String title, JsonArray arr) {
        sb.append(title).append("\n");
        if (arr.isEmpty()) sb.append("  (none yet)\n");
        int n = 0;
        for (JsonElement e : arr) {
            JsonObject j = e.getAsJsonObject();
            sb.append("  ").append(++n).append(". ").append(j.get("dim").getAsString())
                    .append(" chunk (").append(j.get("cx").getAsInt()).append(", ").append(j.get("cz").getAsInt()).append(")")
                    .append("  around block ").append(j.get("blockX").getAsInt()).append(", ").append(j.get("blockZ").getAsInt())
                    .append("  players=").append(j.get("players").getAsInt())
                    .append(" incidents=").append(j.get("incidents").getAsInt())
                    .append(" score=").append(j.get("score").getAsDouble());
            if (j.has("expectedPlayers")) sb.append("  (expected by chance ~").append(j.get("expectedPlayers").getAsDouble()).append(")");
            if (j.has("popularArea") && j.get("popularArea").getAsBoolean()) sb.append("  [POPULAR AREA: many disconnects expected here]");
            if (j.get("plotLike").getAsBoolean()) sb.append("  [plot/sub-level storage area]");
            sb.append("\n     players: ");
            JsonArray names = j.getAsJsonArray("playerNames");
            for (int i = 0; i < names.size(); i++) sb.append(i > 0 ? ", " : "").append(names.get(i).getAsString());
            sb.append("   last: ").append(j.get("lastSeen").getAsString()).append("\n");
            JsonArray bes = j.getAsJsonArray("blockEntitiesHere");
            if (!bes.isEmpty()) {
                sb.append("     block entities here: ");
                for (int i = 0; i < bes.size(); i++) {
                    JsonObject b = bes.get(i).getAsJsonObject();
                    sb.append(i > 0 ? ", " : "").append(b.get("type").getAsString()).append(" x").append(b.get("count").getAsInt());
                }
                sb.append("\n");
            }
        }
        sb.append("\n");
    }
}
