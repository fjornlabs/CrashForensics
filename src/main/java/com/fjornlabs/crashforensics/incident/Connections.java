package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentCode;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks for relations between everything that is recorded: incidents, bug reports, health and lag events, the server log
 * watch, mod and config changes and the alerts. Each relation says what is connected, why, and how sure it is:
 * <ul>
 *   <li>early warning: a crash's cause was already in the server log before it happened;</li>
 *   <li>after a change: crashes or new log errors that name a mod start right after that mod was added or updated, or a new
 *       kind of crash appears after a mod or config change;</li>
 *   <li>bug reports: sent during a lag or health problem, near a crash of the same player, where players crash (place
 *       alert), together with errors in the log, naming a mod that crashes; reports that describe the same thing;</li>
 *   <li>health: errors logged during a TPS drop or stutter, players losing the connection during it.</li>
 * </ul>
 * Built on the writer thread with the alerts (bounded: newest 400 incidents, 300 log problems, 200 relations). Reads
 * nothing itself.
 */
public final class Connections {
    private Connections() {
    }

    /**
     * Everything recorded, already loaded. causes: incident id -> its cause keys ("rule:x" / "mod:x") with titles.
     */
    public record Input(List<IncidentView> views, Map<String, Map<String, String>> causes,
                        Function<String, String> reportText,
                        JsonArray modChanges, JsonArray configChanges, List<JsonObject> logProblems, JsonObject alerts,
                        Set<String> modIds, Set<String> dismissed, long now) {
    }

    private static final long MIN = 60_000L, HOUR = 3_600_000L, DAY = 86_400_000L;
    private static final int MAX = 200;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Set<String> STOP = Set.of("the", "and", "that", "this", "with", "when", "then", "there", "they", "have", "from", "into", "just",
            "server", "game", "after", "before", "keeps", "some", "what", "were", "where", "while", "again", "still", "does", "doesn", "dont", "didn",
            "cant", "won", "not", "but", "for", "you", "your", "was", "are", "its", "all", "can", "get", "got", "every", "time", "times", "also", "very",
            "like", "back", "only", "really", "please", "help", "problem", "issue", "bug", "something", "thing", "things");

    public static JsonObject build(Input in) {
        List<JsonObject> out = new ArrayList<>();
        List<IncidentView> all = new ArrayList<>(in.views());
        all.sort((a, b) -> Long.compare(b.timeMs(), a.timeMs()));
        if (all.size() > 400) all = all.subList(0, 400);
        List<IncidentView> crashes = new ArrayList<>(), reports = new ArrayList<>(), health = new ArrayList<>();
        for (IncidentView v : all) {
            String c = v.category() == null ? "" : v.category();
            if (c.equals("report")) reports.add(v);
            else if (c.equals("health") || c.equals("lag")) health.add(v);
            else crashes.add(v);
        }
        List<JsonObject> logs = in.logProblems() == null ? List.of() : in.logProblems();

        earlyWarnings(in, crashes, logs, out);
        afterModChanges(in, crashes, logs, out);
        afterConfigChanges(in, crashes, out);
        reportRelations(in, reports, crashes, health, logs, out);
        similarReports(in, reports, out);
        healthRelations(in, health, crashes, logs, out);

        // dedupe, drop dismissed, strongest and newest first, bounded
        Map<String, JsonObject> byId = new LinkedHashMap<>();
        for (JsonObject r : out) {
            String id = idOf(r);
            if (in.dismissed() != null && in.dismissed().contains(id)) continue;
            r.addProperty("id", id);
            byId.putIfAbsent(id, r);
        }
        List<JsonObject> list = new ArrayList<>(byId.values());
        list.sort((a, b) -> {
            int s = Integer.compare(rank(b.get("strength").getAsString()), rank(a.get("strength").getAsString()));
            return s != 0 ? s : Long.compare(b.get("atMs").getAsLong(), a.get("atMs").getAsLong());
        });
        JsonArray arr = new JsonArray();
        for (JsonObject r : list.subList(0, Math.min(MAX, list.size()))) arr.add(r);
        JsonObject o = new JsonObject();
        o.add("relations", arr);
        o.addProperty("generatedMs", in.now());
        return o;
    }

    // ------------------------------------------------------------------ the finders

    /**
     * A crash whose cause (rule) was already in the server log, up to 7 days before it.
     */
    private static void earlyWarnings(Input in, List<IncidentView> crashes, List<JsonObject> logs, List<JsonObject> out) {
        Map<String, JsonObject> byRule = new HashMap<>();
        for (JsonObject p : logs)
            if (p.has("ruleId"))
                byRule.merge(p.get("ruleId").getAsString(), p, (a, b) -> a.get("firstMs").getAsLong() <= b.get("firstMs").getAsLong() ? a : b);
        for (IncidentView v : crashes) {
            Map<String, String> c = in.causes().getOrDefault(v.id(), Map.of());
            for (var e : c.entrySet()) {
                if (!e.getKey().startsWith("rule:")) continue;
                JsonObject p = byRule.get(e.getKey().substring(5));
                if (p == null) continue;
                long first = p.get("firstMs").getAsLong();
                if (first >= v.timeMs() - MIN || v.timeMs() - first > 7 * DAY) continue;
                out.add(rel("early-warning", "high", v.timeMs(),
                        "The cause of " + code(v) + " was in the server log before it happened",
                        "\"" + e.getValue() + "\" was logged first " + ago(v.timeMs() - first) + " before the crash (" + p.get("count").getAsLong() + " times in total). Watching the Server log section catches the next one early.",
                        incident(v), log(p)));
                break;
            }
        }
    }

    /**
     * Crashes and new log errors naming a mod right after it was added or updated; new kinds of crashes after a mod change.
     */
    private static void afterModChanges(Input in, List<IncidentView> crashes, List<JsonObject> logs, List<JsonObject> out) {
        if (in.modChanges() == null) return;
        int n = 0;
        for (JsonElement el : in.modChanges()) {
            if (n++ >= 20 || !(el instanceof JsonObject ch)) break;
            long t = ch.get("atMs").getAsLong();
            Map<String, String> changed = new LinkedHashMap<>();   // mod -> "updated to 1.2" / "added"
            for (JsonElement x : ch.getAsJsonArray("changes")) {
                JsonObject c = x.getAsJsonObject();
                String kind = c.get("kind").getAsString();
                if (kind.equals("removed")) continue;
                changed.put(c.get("mod").getAsString().toLowerCase(Locale.ROOT), kind.equals("added") ? "added" : "updated to " + c.get("to").getAsString());
            }
            String changeLabel = "Mod change " + WHEN.format(Instant.ofEpochMilli(t)) + " UTC";
            // crashes blaming a changed mod within 7 days
            for (var m : changed.entrySet()) {
                List<IncidentView> hit = new ArrayList<>();
                for (IncidentView v : crashes)
                    if (v.timeMs() >= t && v.timeMs() - t <= 7 * DAY && in.causes().getOrDefault(v.id(), Map.of()).containsKey("mod:" + m.getKey()))
                        hit.add(v);
                int before = 0;
                for (IncidentView v : crashes)
                    if (v.timeMs() < t && t - v.timeMs() <= 7 * DAY && in.causes().getOrDefault(v.id(), Map.of()).containsKey("mod:" + m.getKey()))
                        before++;
                if (hit.size() >= 1 && hit.size() > before) {
                    List<JsonObject> items = new ArrayList<>();
                    items.add(item("modchange", String.valueOf(t), changeLabel));
                    for (IncidentView v : hit.subList(0, Math.min(6, hit.size()))) items.add(incident(v));
                    out.add(rel("after-change", hit.size() >= 2 ? "high" : "medium", hit.get(0).timeMs(),
                            hit.size() + " crash" + (hit.size() == 1 ? "" : "es") + " blame " + m.getKey() + " since it was " + m.getValue(),
                            "In the 7 days before the change " + (before == 0 ? "no crash" : before + " crash" + (before == 1 ? "" : "es")) + " blamed it. Check that version's changelog (Mods tab) or try the version before.",
                            items.toArray(new JsonObject[0])));
                }
                // log problems naming the mod, first seen within 2 days after
                for (JsonObject p : logs) {
                    long first = p.get("firstMs").getAsLong();
                    if (first < t || first - t > 2 * DAY || !mentions(p, m.getKey())) continue;
                    out.add(rel("after-change", "medium", first,
                            "New " + p.get("level").getAsString().toLowerCase(Locale.ROOT) + " from " + m.getKey() + " since it was " + m.getValue(),
                            "It first appeared " + ago(first - t) + " after the mod change and was logged " + p.get("count").getAsLong() + " times.",
                            item("modchange", String.valueOf(t), changeLabel), log(p)));
                }
            }
            newKinds(in, crashes, t, changeLabel, "modchange", out);
        }
    }

    /**
     * A new kind of crash (a cause seen 2+ times in the 7 days after, never in the 14 days before) after a config change.
     */
    private static void afterConfigChanges(Input in, List<IncidentView> crashes, List<JsonObject> out) {
        if (in.configChanges() == null) return;
        int n = 0;
        for (JsonElement el : in.configChanges()) {
            if (n++ >= 20 || !(el instanceof JsonObject ch)) break;
            long t = ch.get("atMs").getAsLong();
            List<String> files = new ArrayList<>();
            for (JsonElement x : ch.getAsJsonArray("changes"))
                if (files.size() < 4) files.add(x.getAsJsonObject().get("file").getAsString());
            newKinds(in, crashes, t, "Config change " + WHEN.format(Instant.ofEpochMilli(t)) + " UTC (" + String.join(", ", files) + ")", "configchange", out);
        }
    }

    private static void newKinds(Input in, List<IncidentView> crashes, long t, String label, String type, List<JsonObject> out) {
        Set<String> before = new HashSet<>();
        Map<String, List<IncidentView>> after = new LinkedHashMap<>();
        Map<String, String> titles = new HashMap<>();
        for (IncidentView v : crashes) {
            Map<String, String> c = in.causes().getOrDefault(v.id(), Map.of());
            if (v.timeMs() < t && t - v.timeMs() <= 14 * DAY) before.addAll(c.keySet());
            else if (v.timeMs() >= t && v.timeMs() - t <= 7 * DAY) for (var e : c.entrySet()) {
                after.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(v);
                titles.put(e.getKey(), e.getValue());
            }
        }
        boolean anyBefore = crashes.stream().anyMatch(v -> v.timeMs() < t && t - v.timeMs() <= 14 * DAY);
        if (!anyBefore) return;   // no history to compare with
        for (var e : after.entrySet()) {
            if (before.contains(e.getKey()) || e.getValue().size() < 2 || !e.getKey().startsWith("rule:")) continue;
            List<JsonObject> items = new ArrayList<>();
            items.add(item(type, String.valueOf(t), label));
            for (IncidentView v : e.getValue().subList(0, Math.min(6, e.getValue().size()))) items.add(incident(v));
            out.add(rel("after-change", "medium", e.getValue().get(e.getValue().size() - 1).timeMs(),
                    "New kind of crash after the " + (type.equals("modchange") ? "mod" : "config") + " change: " + titles.get(e.getKey()),
                    e.getValue().size() + " crashes with this cause in the 7 days after the change; none in the 14 days before.",
                    items.toArray(new JsonObject[0])));
        }
    }

    /**
     * What each bug report lines up with.
     */
    private static void reportRelations(Input in, List<IncidentView> reports, List<IncidentView> crashes, List<IncidentView> health, List<JsonObject> logs, List<JsonObject> out) {
        JsonArray peaks = in.alerts() != null && in.alerts().get("chunkPeaks") instanceof JsonArray a ? a : new JsonArray();
        Set<String> alertMods = new HashSet<>();
        if (in.alerts() != null && in.alerts().get("modSuspects") instanceof JsonArray ms) for (JsonElement e : ms)
            alertMods.add(e.getAsJsonObject().get("mod").getAsString().toLowerCase(Locale.ROOT));
        for (IncidentView r : reports) {
            if (in.now() - r.timeMs() > 30 * DAY) continue;
            // during a lag or health problem
            for (IncidentView h : health) {
                long d = r.timeMs() - h.timeMs();
                if (d >= -5 * MIN && d <= 20 * MIN) {
                    out.add(rel("report", "medium", r.timeMs(), "Bug report " + code(r) + " was sent during " + (h.category().equals("lag") ? "a lag spike" : "a server health problem"),
                            "The report came " + (d >= 0 ? ago(d) + " after" : ago(-d) + " before") + " " + code(h) + ". The player probably felt that problem.", incident(r), incident(h)));
                    break;
                }
            }
            // the same player crashed shortly before or after
            for (IncidentView c : crashes) {
                if (!samePlayer(r, c)) continue;
                long d = c.timeMs() - r.timeMs();
                if (Math.abs(d) <= 3 * HOUR) {
                    out.add(rel("report", "medium", Math.max(r.timeMs(), c.timeMs()), code(r) + " and " + code(c) + ": " + r.name() + " reported a problem and " + (d >= 0 ? "crashed " + ago(d) + " later" : "had crashed " + ago(-d) + " before"),
                            "Look at both together: the report may describe what led to the crash.", incident(r), incident(c)));
                    break;
                }
            }
            // where players crash
            if (r.lastDim() != null && !r.lastDim().isEmpty()) for (JsonElement e : peaks) {
                JsonObject p = e.getAsJsonObject();
                if (!r.lastDim().equals(str(p, "dim"))) continue;
                if (Math.abs(p.get("cx").getAsInt() - r.lastCx()) <= 2 && Math.abs(p.get("cz").getAsInt() - r.lastCz()) <= 2) {
                    out.add(rel("report", "high", r.timeMs(), "Bug report " + code(r) + " comes from a place where players crash",
                            "Chunk " + p.get("cx").getAsInt() + ", " + p.get("cz").getAsInt() + " in " + str(p, "dim") + " is a place alert. The report may describe what is wrong there.",
                            incident(r), item("alert", str(p, "dim") + "|" + p.get("cx").getAsInt() + "|" + p.get("cz").getAsInt(), "Place alert: chunk " + p.get("cx").getAsInt() + ", " + p.get("cz").getAsInt())));
                    break;
                }
            }
            // errors in the log at the same time
            JsonObject loud = null;
            int loudN = 0;
            for (JsonObject p : logs) {
                int k = around(p, r.timeMs(), 10 * MIN);
                if (k > loudN) {
                    loudN = k;
                    loud = p;
                }
            }
            if (loud != null && loudN >= 5)
                out.add(rel("report", "low", r.timeMs(), "When " + code(r) + " was sent, the server log had " + (loud.has("ruleTitle") ? "\"" + loud.get("ruleTitle").getAsString() + "\"" : "errors from " + loud.get("logger").getAsString()),
                        loudN + " times within 10 minutes of the report.", incident(r), log(loud)));
            // names a mod that crashes
            String text = in.reportText().apply(r.id());
            if (text != null && !text.isEmpty()) {
                String low = text.toLowerCase(Locale.ROOT);
                for (String mod : in.modIds()) {
                    if (mod.length() < 4 || !Pattern.compile("\\b" + Pattern.quote(mod) + "\\b").matcher(low).find())
                        continue;
                    List<IncidentView> blamed = new ArrayList<>();
                    for (IncidentView c : crashes)
                        if (in.causes().getOrDefault(c.id(), Map.of()).containsKey("mod:" + mod)) blamed.add(c);
                    if (blamed.isEmpty() && !alertMods.contains(mod)) continue;
                    List<JsonObject> items = new ArrayList<>();
                    items.add(incident(r));
                    for (IncidentView c : blamed.subList(0, Math.min(4, blamed.size()))) items.add(incident(c));
                    if (alertMods.contains(mod)) items.add(item("alert", "mod|" + mod, "Mod alert: " + mod));
                    out.add(rel("report", alertMods.contains(mod) ? "high" : "medium", r.timeMs(), "Bug report " + code(r) + " names " + mod + ", which " + (blamed.isEmpty() ? "is a mod alert" : "is blamed in " + blamed.size() + " crash" + (blamed.size() == 1 ? "" : "es")),
                            "The player may be describing the same problem the crashes show.", items.toArray(new JsonObject[0])));
                    break;
                }
            }
            // other reports from the same place in 14 days
            if (r.lastDim() != null && !r.lastDim().isEmpty()) {
                List<IncidentView> same = new ArrayList<>();
                for (IncidentView o : reports)
                    if (!o.id().equals(r.id()) && r.lastDim().equals(o.lastDim()) && Math.abs(o.lastCx() - r.lastCx()) <= 2 && Math.abs(o.lastCz() - r.lastCz()) <= 2 && Math.abs(o.timeMs() - r.timeMs()) <= 14 * DAY)
                        same.add(o);
                if (!same.isEmpty() && same.stream().allMatch(o -> o.timeMs() < r.timeMs())) {   // listed once, at the newest report
                    List<JsonObject> items = new ArrayList<>();
                    items.add(incident(r));
                    for (IncidentView o : same.subList(0, Math.min(5, same.size()))) items.add(incident(o));
                    out.add(rel("report", same.size() >= 2 ? "high" : "medium", r.timeMs(), (same.size() + 1) + " bug reports from the same place",
                            "All within 2 chunks of " + r.lastCx() + ", " + r.lastCz() + " in " + r.lastDim() + ". Something there is likely broken.", items.toArray(new JsonObject[0])));
                }
            }
        }
    }

    /**
     * Reports in 14 days that use the same unusual words (at least 3 shared, 35 % overlap), by different players.
     */
    private static void similarReports(Input in, List<IncidentView> reports, List<JsonObject> out) {
        List<IncidentView> recent = new ArrayList<>();
        Map<String, Set<String>> words = new HashMap<>();
        for (IncidentView r : reports) {
            if (in.now() - r.timeMs() > 14 * DAY || recent.size() >= 100) continue;
            Set<String> w = words(in.reportText().apply(r.id()));
            if (w.size() < 3) continue;
            recent.add(r);
            words.put(r.id(), w);
        }
        int[] parent = new int[recent.size()];
        for (int i = 0; i < parent.length; i++) parent[i] = i;
        Map<String, Set<String>> shared = new HashMap<>();
        for (int i = 0; i < recent.size(); i++)
            for (int j = i + 1; j < recent.size(); j++) {
                Set<String> a = words.get(recent.get(i).id()), b = words.get(recent.get(j).id());
                Set<String> both = new TreeSet<>(a);
                both.retainAll(b);
                Set<String> any = new HashSet<>(a);
                any.addAll(b);
                if (both.size() >= 3 && both.size() >= 0.35 * any.size() && !samePlayer(recent.get(i), recent.get(j))) {
                    int ri = find(parent, i), rj = find(parent, j);
                    parent[ri] = rj;
                    shared.computeIfAbsent(String.valueOf(Math.min(i, j)), k -> new TreeSet<>()).addAll(both);
                }
            }
        Map<Integer, List<Integer>> groups = new HashMap<>();
        for (int i = 0; i < recent.size(); i++) groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(i);
        for (List<Integer> g : groups.values()) {
            if (g.size() < 2) continue;
            Set<String> common = new TreeSet<>(words.get(recent.get(g.get(0)).id()));
            for (int i : g) common.retainAll(words.get(recent.get(i).id()));
            if (common.isEmpty()) for (int i : g) {
                Set<String> s = shared.get(String.valueOf(i));
                if (s != null) {
                    common.addAll(s);
                    break;
                }
            }
            List<JsonObject> items = new ArrayList<>();
            long newest = 0;
            for (int i : g.subList(0, Math.min(6, g.size()))) {
                items.add(incident(recent.get(i)));
                newest = Math.max(newest, recent.get(i).timeMs());
            }
            out.add(rel("similar-reports", g.size() >= 3 ? "high" : "medium", newest, g.size() + " players describe the same problem",
                    "Their bug reports share the words: " + String.join(", ", common.stream().limit(6).toList()) + ".", items.toArray(new JsonObject[0])));
        }
    }

    /**
     * Errors logged during a health problem, and players losing the connection during it.
     */
    private static void healthRelations(Input in, List<IncidentView> health, List<IncidentView> crashes, List<JsonObject> logs, List<JsonObject> out) {
        for (IncidentView h : health) {
            if (in.now() - h.timeMs() > 14 * DAY) continue;
            JsonObject loud = null;
            int loudN = 0;
            for (JsonObject p : logs) {
                int k = around(p, h.timeMs(), 10 * MIN);
                if (k > loudN && k >= 3 * Math.max(1, usual(p, h.timeMs(), 10 * MIN))) {
                    loudN = k;
                    loud = p;
                }
            }
            String what = h.category().equals("lag") ? "the lag spike" : "this health problem";
            if (loud != null && loudN >= 3)
                out.add(rel("health", "medium", h.timeMs(), "During " + code(h) + ", the server log had a burst of " + (loud.has("ruleTitle") ? "\"" + loud.get("ruleTitle").getAsString() + "\"" : loud.get("level").getAsString().toLowerCase(Locale.ROOT) + "s from " + loud.get("logger").getAsString()),
                        loudN + " times within 10 minutes of " + what + ", far more than usual. It may be the cause or a symptom.", incident(h), log(loud)));
            if (!"tps".equals(h.phase()) && !"tick-spikes".equals(h.phase()) && !"gc-pressure".equals(h.phase()) && !"cpu-high".equals(h.phase()) && !h.category().equals("lag"))
                continue;
            List<IncidentView> drops = new ArrayList<>();
            for (IncidentView c : crashes) {
                long d = c.timeMs() - h.timeMs();
                String cat = c.category() == null ? "" : c.category();
                if (d >= -2 * MIN && d <= 10 * MIN && (cat.equals("timeout") || cat.equals("abrupt") || cat.equals("network")))
                    drops.add(c);
            }
            if (drops.size() >= 2) {
                List<JsonObject> items = new ArrayList<>();
                items.add(incident(h));
                for (IncidentView c : drops.subList(0, Math.min(6, drops.size()))) items.add(incident(c));
                out.add(rel("health", "high", h.timeMs(), drops.size() + " players lost the connection during " + code(h),
                        "Their disconnects (timeouts, lost connections) came within minutes of " + what + ": the server, not their games, is the likely cause.", items.toArray(new JsonObject[0])));
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * How often a log problem was logged within ±window of t (10-minute buckets).
     */
    private static int around(JsonObject p, long t, long window) {
        int n = 0;
        if (!(p.get("hours") instanceof JsonArray h)) return 0;
        for (JsonElement r : h) {
            long start = r.getAsJsonArray().get(0).getAsLong();
            if (start + 600_000L >= t - window && start <= t + window) n += r.getAsJsonArray().get(1).getAsInt();
        }
        return n;
    }

    /**
     * A log problem's usual count per 10 minutes, outside ±window of t (so a burst does not raise its own baseline).
     */
    private static int usual(JsonObject p, long t, long window) {
        if (!(p.get("hours") instanceof JsonArray h) || h.isEmpty()) return 0;
        long sum = 0;
        int n = 0;
        for (JsonElement r : h) {
            long start = r.getAsJsonArray().get(0).getAsLong();
            if (start + 600_000L >= t - window && start <= t + window) continue;
            sum += r.getAsJsonArray().get(1).getAsInt();
            n++;
        }
        return n == 0 ? 0 : (int) Math.ceil(sum / (double) n);
    }

    /**
     * The log problem names the mod (logger package, message or exception).
     */
    private static boolean mentions(JsonObject p, String mod) {
        String hay = (str(p, "logger") + " " + str(p, "message") + " " + str(p, "stack")).toLowerCase(Locale.ROOT);
        return mod.length() >= 3 && Pattern.compile("(?<![a-z0-9])" + Pattern.quote(mod) + "(?![a-z0-9])").matcher(hay).find();
    }

    private static Set<String> words(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        Matcher m = Pattern.compile("[a-z][a-z0-9_]{3,}").matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) if (!STOP.contains(m.group()))
            out.add(m.group().endsWith("s") && m.group().length() > 4 ? m.group().substring(0, m.group().length() - 1) : m.group());
        return out;
    }

    private static int find(int[] p, int i) {
        while (p[i] != i) {
            p[i] = p[p[i]];
            i = p[i];
        }
        return i;
    }

    private static boolean samePlayer(IncidentView a, IncidentView b) {
        if (a.uuid() != null && !a.uuid().isBlank() && b.uuid() != null && !b.uuid().isBlank())
            return a.uuid().equalsIgnoreCase(b.uuid());
        return a.name() != null && !a.name().isEmpty() && a.name().equalsIgnoreCase(b.name());
    }

    private static JsonObject rel(String kind, String strength, long atMs, String title, String detail, JsonObject... items) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("strength", strength);
        o.addProperty("atMs", atMs);
        o.addProperty("title", title);
        o.addProperty("detail", detail);
        JsonArray a = new JsonArray();
        for (JsonObject i : items) a.add(i);
        o.add("items", a);
        return o;
    }

    private static JsonObject item(String type, String ref, String label) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("ref", ref);
        o.addProperty("label", label);
        return o;
    }

    private static JsonObject incident(IncidentView v) {
        String who = v.name() == null || v.name().isEmpty() ? "" : " " + v.name();
        return item(v.category() != null && v.category().equals("report") ? "report" : "incident", v.id(), code(v) + who + " · " + IncidentReport.kindTitle(v.category()));
    }

    private static JsonObject log(JsonObject p) {
        String label = p.has("ruleTitle") ? p.get("ruleTitle").getAsString() : p.get("level").getAsString() + " from " + p.get("logger").getAsString();
        return item("log", p.get("key").getAsString(), "Server log: " + (label.length() > 80 ? label.substring(0, 79) + "…" : label));
    }

    private static String code(IncidentView v) {
        return IncidentCode.of(v.id());
    }

    private static String ago(long ms) {
        ms = Math.max(0, ms);
        if (ms < HOUR) return Math.max(1, ms / MIN) + " min";
        if (ms < 2 * DAY) return ms / HOUR + " h";
        return ms / DAY + " days";
    }

    private static int rank(String s) {
        return switch (s) {
            case "high" -> 3;
            case "medium" -> 2;
            default -> 1;
        };
    }

    /**
     * Stable id: the kind and the connected things, so a dismissed relation stays dismissed when it is found again.
     */
    static String idOf(JsonObject r) {
        TreeSet<String> refs = new TreeSet<>();
        for (JsonElement e : r.getAsJsonArray("items"))
            refs.add(e.getAsJsonObject().get("type").getAsString() + ":" + e.getAsJsonObject().get("ref").getAsString());
        String key = r.get("kind").getAsString() + "|" + r.get("title").getAsString().replaceAll("\\d+", "#") + "|" + String.join(",", refs.stream().limit(2).toList());
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }
}
