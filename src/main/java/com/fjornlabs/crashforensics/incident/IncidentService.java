package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.analyzer.Analyzer;
import com.fjornlabs.crashforensics.analyzer.Report;
import com.fjornlabs.crashforensics.analyzer.RuleSet;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What staff can do with an incident, in one place: notes, ticket links, attached logs (upload, paste, link), the analysis of
 * those logs, and the standalone "analyze this and throw it away" tool. Used by the panel.
 * No Minecraft classes. Every change rebuilds the incident's report.html.
 * Only one analysis runs at a time (the analyzer can take seconds on a huge log); others wait briefly, then are told to retry.
 */
public final class IncidentService {
    private final IncidentStore store;
    private final Path rulesFile;
    private final StaffRules staffRules;
    private final Object analysisLock = new Object();
    private final Path gameDir;
    private final Supplier<String> suspectsJson;
    private final LongSupplier clock;
    private final Consumer<String> warn;
    private final LogFetcher fetcher;
    private final Semaphore slot = new Semaphore(1, true);

    public IncidentService(IncidentStore store, Path rulesFile, Path gameDir, Supplier<String> suspectsJson, LongSupplier clock, Consumer<String> warn, LogFetcher fetcher) {
        this.store = store; this.rulesFile = rulesFile; this.staffRules = new StaffRules(rulesFile); this.gameDir = gameDir; this.suspectsJson = suspectsJson;
        this.clock = clock; this.warn = warn; this.fetcher = fetcher;
    }

    public IncidentStore store() { return store; }

    private volatile ModInventory mods;
    public void setModInventory(ModInventory m) { this.mods = m; }
    private volatile FixStore fixes;
    public void setFixStore(FixStore f) { this.fixes = f; }

    // ------------------------------------------------------------------ known fixes

    /** Something a fix can belong to: a finding's rule ("rule:id") or a mod ("mod:id"). role: root, fallout, info or diff. */
    public record FixTarget(String key, String label, String role) {}

    /** What this incident's fixes can be attached to: the rules that matched its logs, the mods they blame, and the player's mod differences. */
    public List<FixTarget> fixTargets(String id) {
        java.util.Map<String, FixTarget> out = new java.util.LinkedHashMap<>();
        // rules that describe every crash (summary, thread, system) would make a fix match everything
        java.util.Set<String> generic = new java.util.HashSet<>();
        for (var r : RuleSet.load(rulesFile).rules()) if (r.generic) generic.add(r.id);
        for (String part : new String[] {"root", "fallout", "info"}) {
            for (JsonElement e : store.readAnalysis(id)) {
                if (!(e instanceof JsonObject a) || !(a.get("report") instanceof JsonObject rep) || !(rep.get(part) instanceof JsonArray list)) continue;
                for (JsonElement x : list) {
                    if (!(x instanceof JsonObject f) || f.get("rule") == null || out.size() >= 40) continue;
                    String rule = f.get("rule").getAsString(), title = f.has("title") ? Text.note(f.get("title").getAsString(), 120) : rule;
                    if (generic.contains(rule) || !FixStore.TARGET.matcher("rule:" + rule).matches()) continue;
                    out.putIfAbsent("rule:" + rule, new FixTarget("rule:" + rule, title, part));
                    String mod = part.equals("info") ? null : ModSuspects.modOf(f);
                    if (mod != null) out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " (named in: " + title + ")", part));
                }
            }
        }
        ModInventory mi = mods;
        String text = store.readIncident(id);
        if (mi != null && text != null) {
            try {
                JsonObject inc = JsonParser.parseString(text).getAsJsonObject();
                if (inc.get("player") instanceof JsonObject pl && pl.has("name")) {
                    JsonObject d = mi.diffFor(pl.get("name").getAsString(), pl.has("uuid") ? pl.get("uuid").getAsString() : "", clock.getAsLong());
                    if (d != null) {
                        if (d.get("onlyOnServer") instanceof JsonArray miss) for (JsonElement m : miss) {
                            String mod = m.getAsString().split(" ", 2)[0];
                            if (out.size() < 40 && FixStore.TARGET.matcher("mod:" + mod).matches()) out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " is missing on the player's game", "diff"));
                        }
                        if (d.get("differentVersion") instanceof JsonArray dv) for (JsonElement m : dv) {
                            if (!(m instanceof JsonObject o) || !o.has("id")) continue;
                            String mod = o.get("id").getAsString();
                            if (out.size() < 40 && FixStore.TARGET.matcher("mod:" + mod).matches())
                                out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " has a different version on the player's game", "diff"));
                        }
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        return new ArrayList<>(out.values());
    }

    /** Records what fixed this incident. Targets must be ones this incident actually has. */
    public void addFix(String id, String text, boolean tellPlayers, List<String> targets, String by) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (FixTarget t : fixTargets(id)) allowed.add(t.key());
        List<String> ok = targets.stream().filter(allowed::contains).toList();
        fs.add(text, tellPlayers, ok, id, by, clock.getAsLong());
    }

    /** "This suggested fix worked here": counts an existing fix for this incident. Only fixes that match this incident. */
    public void confirmFix(String id, String fixId, String by) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        List<String> keys = fixTargets(id).stream().map(FixTarget::key).toList();
        if (fs.forTargets(keys).stream().noneMatch(f -> f.id().equals(fixId))) throw new Refused("That fix is not suggested for this incident.");
        fs.confirm(fixId, id, by, clock.getAsLong());
        if (!"resolved".equals(store.status(id))) setStatus(id, "resolved", by);   // the fix worked, so the incident is solved
    }

    /**
     * Crash reports that no rule explains (no probable cause and no knock-on finding; deliberate F3 + C crashes left out),
     * grouped by their exception line with numbers blanked out. Newest incidents first, at most 500 looked at.
     */
    public JsonObject unmatchedJson(List<IncidentView> views) {
        java.util.Map<String, JsonObject> groups = new java.util.LinkedHashMap<>();
        List<IncidentView> recent = views.stream().sorted(Comparator.comparingLong(IncidentView::timeMs).reversed()).limit(500).toList();
        for (IncidentView v : recent) {
            if (!store.exists(v.id())) continue;
            for (JsonElement e : store.readAnalysis(v.id())) {
                if (!(e instanceof JsonObject a) || !(a.get("report") instanceof JsonObject rep)) continue;
                if (!"crash-report".equals(rep.has("type") ? rep.get("type").getAsString() : "")) continue;
                if (size(rep, "root") > 0 || size(rep, "fallout") > 0) continue;
                String what = "", exc = "";
                boolean deliberate = false;
                if (rep.get("info") instanceof JsonArray info) for (JsonElement x : info) {
                    if (!(x instanceof JsonObject f) || f.get("rule") == null) continue;
                    String rule = f.get("rule").getAsString();
                    if (rule.equals("crash.manual-debug")) deliberate = true;
                    if (rule.equals("crash.summary") && f.get("values") instanceof JsonObject vals) {
                        if (vals.has("what")) what = vals.get("what").getAsString();
                        if (vals.has("exception")) exc = vals.get("exception").getAsString();
                    }
                }
                if (deliberate) continue;
                String shown = exc.isEmpty() ? what : exc;
                if (shown.isEmpty()) shown = "(no exception line found)";
                String key = shown.replaceAll("0x[0-9a-fA-F]+|\\d+", "#").toLowerCase(java.util.Locale.ROOT);
                JsonObject g = groups.get(key);
                if (g == null) {
                    if (groups.size() >= 100) continue;
                    g = new JsonObject();
                    g.addProperty("exception", Text.note(shown, 300));
                    g.addProperty("description", Text.note(what, 200));
                    g.addProperty("count", 0);
                    g.add("incidents", new JsonArray());
                    g.addProperty("lastMs", v.timeMs());
                    groups.put(key, g);
                }
                g.addProperty("count", g.get("count").getAsInt() + 1);
                JsonArray ids = g.getAsJsonArray("incidents");
                boolean have = false;
                for (JsonElement x : ids) if (x.getAsString().equals(v.id())) have = true;
                if (!have && ids.size() < 10) ids.add(v.id());
            }
        }
        List<JsonObject> list = new ArrayList<>(groups.values());
        list.sort(Comparator.comparingInt((JsonObject g) -> -g.get("count").getAsInt()).thenComparingLong(g -> -g.get("lastMs").getAsLong()));
        JsonArray out = new JsonArray();
        list.forEach(out::add);
        JsonObject o = new JsonObject();
        o.add("unmatched", out);
        return o;
    }

    private static int size(JsonObject o, String k) { return o.get(k) instanceof JsonArray a ? a.size() : 0; }

    /** /lastcrash: the crash date and a fix marked "tell players", if there is one. Nothing from the logs. */
    public List<String> lastCrashLines(String id) {
        List<String> out = new ArrayList<>();
        String text = store.readIncident(id);
        if (text == null) return out;
        JsonObject inc;
        try { inc = JsonParser.parseString(text).getAsJsonObject(); } catch (RuntimeException e) { return out; }
        String t = inc.has("time") ? inc.get("time").getAsString() : "";
        String when = t.length() >= 16 ? t.substring(0, 10) + " " + t.substring(11, 16) + " UTC" : "unknown time";
        // Only the date and a staff-written fix go to the player, never text from the logs.
        out.add("Your last crash: " + when + ".");
        FixStore fs = fixes;
        FixStore.Fix fix = null;
        if (fs != null) {
            List<String> keys = fixTargets(id).stream().map(FixTarget::key).toList();
            fix = fs.forTargets(keys).stream().filter(FixStore.Fix::tellPlayers).findFirst().orElse(null);
        }
        if (fix != null) out.add("What fixed this before" + (fix.count() > 1 ? " (" + fix.count() + " times)" : "") + ": " + fix.text());
        else out.add("There is no known fix for it yet. Staff can look into it.");
        out.replaceAll(s -> s.replace("\u00a7", "").replace('\n', ' '));
        return out;
    }

    /**
     * One-off clean-up for incidents from before the Game session section: a "client-session-report.txt" log is turned into
     * session.json and removed as a log. Incidents that already have a session, or whose text does not parse, are left alone.
     * @return how many incidents were converted. Never throws.
     */
    public int migrateSessionLogs() {
        int n = 0;
        for (String id : store.ids()) {
            try {
                if (store.readSession(id) != null) continue;
                IncidentStore.LogInfo log = store.logs(id).stream().filter(l -> l.name().equals("client-session-report.txt")).findFirst().orElse(null);
                if (log == null) continue;
                JsonObject s = SessionInfo.parse(store.readLog(id, log.file()));
                if (s == null) continue;
                s.addProperty("receivedMs", log.atMs());
                String by = log.addedBy();
                s.addProperty("from", by.startsWith("client (") && by.endsWith(")") ? by.substring(8, by.length() - 1) : by);
                store.writeSession(id, s);
                store.removeLog(id, log.file());
                rebuildReport(id);
                n++;
            } catch (RuntimeException e) {
                warn.accept("could not convert the session report of " + id + ": " + e.getClass().getSimpleName());
            }
        }
        return n;
    }

    /** All fixes for the panel's Fixes tab, with readable names for their targets. */
    public JsonObject fixesJson() {
        JsonObject o = new JsonObject();
        JsonArray out = new JsonArray();
        FixStore fs = fixes;
        if (fs != null) {
            java.util.Map<String, String> titles = new java.util.HashMap<>();
            for (var r : RuleSet.load(rulesFile).rules()) titles.put(r.id, r.title.replaceAll("\\$\\{[A-Za-z0-9]+\\}", "\u2026"));
            for (FixStore.Fix f : fs.all()) {
                JsonObject x = FixStore.json(f);
                x.addProperty("count", f.count());
                JsonArray labels = new JsonArray();
                for (String k : f.targets()) {
                    if (k.startsWith("rule:")) { String id = k.substring(5); labels.add(titles.getOrDefault(id, id) + " (" + id + (titles.containsKey(id) ? "" : ", rule no longer exists") + ")"); }
                    else labels.add("Mod " + k.substring(4));
                }
                x.add("labels", labels);
                out.add(x);
            }
        }
        o.add("fixes", out);
        return o;
    }

    /** The most-used fix for one target ("mod:id" or "rule:id") as {text, count}, or null. */
    public JsonObject bestFix(String target) {
        FixStore fs = fixes;
        if (fs == null) return null;
        List<FixStore.Fix> l = fs.forTargets(List.of(target));
        if (l.isEmpty()) return null;
        JsonObject o = new JsonObject();
        o.addProperty("text", l.get(0).text());
        o.addProperty("count", l.get(0).count());
        return o;
    }

    public void editFix(String fixId, String text, boolean tellPlayers, List<String> keepTargets) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        fs.edit(fixId, text, tellPlayers, keepTargets);
    }

    public void removeFix(String fixId) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        fs.remove(fixId);
    }

    private JsonArray knownFixesJson(String id, List<FixTarget> targets) {
        JsonArray out = new JsonArray();
        FixStore fs = fixes;
        if (fs == null || targets.isEmpty()) return out;
        java.util.Map<String, String> labels = new java.util.HashMap<>();
        for (FixTarget t : targets) labels.put(t.key(), t.label());
        for (FixStore.Fix f : fs.forTargets(labels.keySet())) {
            if (out.size() >= 10) break;
            JsonObject o = FixStore.json(f);
            JsonArray matched = new JsonArray();
            for (String k : f.targets()) if (labels.containsKey(k)) matched.add(labels.get(k));
            o.add("matched", matched);
            o.addProperty("count", f.count());
            o.addProperty("fromHere", f.uses().stream().anyMatch(u -> u.incident().equals(id)));
            out.add(o);
        }
        return out;
    }

    /**
     * The chat line for a player who joins after this incident, or null (no fix players may see, or already told).
     * Marks the incident as told. Call off the server thread (reads files).
     */
    public String playerFixMessage(String id) {
        FixStore fs = fixes;
        if (fs == null || !store.exists(id) || fs.wasNotified(id)) return null;
        List<FixTarget> targets = fixTargets(id);
        java.util.Map<String, FixTarget> byKey = new java.util.LinkedHashMap<>();
        for (FixTarget t : targets) byKey.put(t.key(), t);
        // prefer a fix for a probable cause, then knock-on, then the rest
        FixStore.Fix best = null; FixTarget why = null; int bestRank = 9;
        for (FixStore.Fix f : fs.forTargets(byKey.keySet())) {
            if (!f.tellPlayers()) continue;
            for (String k : f.targets()) {
                FixTarget t = byKey.get(k);
                if (t == null) continue;
                int rank = switch (t.role()) { case "root" -> 0; case "fallout" -> 1; case "diff" -> 2; default -> 3; };
                if (rank < bestRank) { best = f; why = t; bestRank = rank; }
            }
        }
        if (best == null) return null;
        if (!fs.markNotified(id)) return null;
        String when = "";
        try {
            JsonObject inc = JsonParser.parseString(store.readIncident(id)).getAsJsonObject();
            String t = inc.get("time").getAsString();
            when = " on " + t.substring(0, 10) + " " + t.substring(11, 16) + " UTC";
        } catch (RuntimeException ignored) { }
        // Only the staff-written fix goes to the player, never text from the logs.
        String msg = "[Crash Forensics] About your crash" + when + ": what fixed this before"
                + (best.count() > 1 ? " (" + best.count() + " times)" : "") + ": " + best.text();
        return Text.note(msg, 400).replace("\u00a7", "").replace('\n', ' ');
    }
    public ModInventory modInventory() { return mods; }

    /** A player's companion sent its mod list (POST /api/client-mods). */
    public int acceptClientMods(JsonObject body) {
        ModInventory m = mods;
        if (m == null) throw new Refused("mod lists are not collected on this server");
        return m.putClientMods(body, clock.getAsLong());
    }
    public record UploadResult(String incidentId, boolean matched, int files) {}

    /** Stores a companion upload (see ClientUploads). Throws Refused with a message that is safe to show the sender. */
    public UploadResult acceptClientUpload(JsonObject body) {
        ClientUploads.Result r = new ClientUploads(store, this, clock).accept(body);
        rebuildReport(r.incidentId());
        return new UploadResult(r.incidentId(), r.matched(), r.files());
    }
    /**
     * The helper process uploads a few seconds after the game dies, usually BEFORE the server notices the lost connection.
     * That upload then became an incident of its own (category "client"). When the server's own incident for the same player
     * is written, this moves the client's files into it and removes the client-only incident. Never throws.
     */
    public void mergeClientIncidents(String newId) {
        try {
            String text = store.readIncident(newId);
            if (text == null) return;
            var nv = com.fjornlabs.crashforensics.core.IncidentView.parse(newId, com.google.gson.JsonParser.parseString(text).getAsJsonObject());
            if (nv == null || "client".equals(nv.category())) return;
            java.util.List<String> ids = store.ids();
            String best = null; long bestTime = Long.MIN_VALUE;   // only the newest matching client upload is absorbed
            for (int i = ids.size() - 1; i >= 0 && i >= ids.size() - 200; i--) {
                String cid = ids.get(i);
                if (cid.equals(newId)) continue;
                String ct = store.readIncident(cid);
                if (ct == null) continue;
                var cv = com.fjornlabs.crashforensics.core.IncidentView.parse(cid, com.google.gson.JsonParser.parseString(ct).getAsJsonObject());
                if (cv == null || !"client".equals(cv.category())) continue;
                boolean same = nv.name().equalsIgnoreCase(cv.name()) || (nv.uuid() != null && cv.uuid() != null && nv.uuid().replace("-", "").equalsIgnoreCase(cv.uuid().replace("-", "")));
                if (!same || Math.abs(nv.timeMs() - cv.timeMs()) > ClientUploads.MATCH_WINDOW_MS) continue;
                if (cv.timeMs() > bestTime) { best = cid; bestTime = cv.timeMs(); }
            }
            if (best == null) return;
            for (var l : store.logs(best)) {
                String body = store.readLog(best, l.file());
                if (body != null && !body.isBlank()) addLogText(newId, l.name(), body, l.addedBy(), l.source());
            }
            for (var n : store.notes(best)) { if (!n.author().isEmpty() && !n.author().startsWith("client")) store.addNote(newId, n.author(), n.text(), n.createdMs()); }
            store.deleteIncident(best);
            warn.accept("merged client upload " + best + " into incident " + newId);
        } catch (RuntimeException e) {
            warn.accept("could not merge client upload into incident " + newId + ": " + e);
        }
    }

    public String status(String id) { return store.status(id); }
    public int analysisRank(String id) { return store.analysisRank(id); }
    public String severityOverride(String id) { var s = store.severity(id); return s == null ? "" : s.severity(); }
    public void setSeverity(String id, String severity, String by) { store.setSeverity(id, severity, by, clock.getAsLong()); }

    public IncidentStore.Counts counts(String id) { return store.counts(id); }

    /** Newest first. */
    public List<String> recentIds(int n) {
        List<String> ids = store.ids();
        List<String> out = new ArrayList<>();
        for (int i = ids.size() - 1; i >= 0 && out.size() < n; i--) out.add(ids.get(i));
        return out;
    }

    // ------------------------------------------------------------------ one incident, everything

    /** Everything the incident page shows, as JSON. Throws Refused if the incident is gone or its file is unreadable. */
    public JsonObject detail(String id) {
        String text = store.readIncident(id);
        if (text == null) throw new Refused("That incident no longer exists or its file is damaged.");
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        JsonObject inc;
        try {
            inc = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new Refused("That incident file is damaged.");
        }
        o.add("incident", inc);
        o.add("ticketLinks", linksJson(store.links(id)));
        o.add("notes", notesJson(store.notes(id)));
        o.add("logs", logsJson(store.logs(id)));
        o.add("analysis", store.readAnalysis(id));
        JsonObject session = store.readSession(id);
        if (session != null) o.add("session", SessionInfo.view(session));
        List<FixTarget> targets = fixTargets(id);
        JsonArray tj = new JsonArray();
        for (FixTarget t : targets) { JsonObject x = new JsonObject(); x.addProperty("key", t.key()); x.addProperty("label", t.label()); x.addProperty("role", t.role()); tj.add(x); }
        o.add("fixTargets", tj);
        o.add("knownFixes", knownFixesJson(id, targets));
        o.addProperty("status", store.status(id));
        var sv = store.severity(id);
        if (sv != null) { JsonObject so = new JsonObject(); so.addProperty("severity", sv.severity()); so.addProperty("by", sv.by()); so.addProperty("atMs", sv.atMs()); o.add("severityOverride", so); }
        JsonArray hist = new JsonArray();
        for (IncidentStore.StatusChange c : store.statusHistory(id)) {
            JsonObject h = new JsonObject();
            h.addProperty("status", c.status()); h.addProperty("by", c.by()); h.addProperty("atMs", c.atMs());
            hist.add(h);
        }
        o.add("statusHistory", hist);
        JsonArray ctx = new JsonArray();
        for (String s : context(id, inc)) ctx.add(s);
        o.add("context", ctx);
        ModInventory mi = mods;
        if (mi != null && inc.get("player") instanceof JsonObject pl && pl.has("name")) {
            JsonObject diff = mi.diffFor(pl.get("name").getAsString(), pl.has("uuid") ? pl.get("uuid").getAsString() : "", clock.getAsLong());
            if (diff != null) o.add("modDiff", diff);
        }
        return o;
    }

    private List<String> context(String id, JsonObject inc) {
        try {
            String sj = suspectsJson.get();
            if (sj == null || sj.isBlank()) return List.of();
            JsonObject suspects = JsonParser.parseString(sj).getAsJsonObject();
            return SuspectContext.forIncident(IncidentView.parse(id, inc), suspects);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Rebuilds report.html. Never throws: a failed rebuild must not undo the change that caused it. */
    public void rebuildReport(String id) {
        try {
            String text = store.readIncident(id);
            if (text == null) return;
            JsonObject inc = JsonParser.parseString(text).getAsJsonObject();
            String html = IncidentReport.build(id, inc, store.readAnalysis(id), store.readSession(id), store.links(id), store.notes(id), store.logs(id), context(id, inc), clock.getAsLong());
            store.writeReport(id, html);
        } catch (RuntimeException e) {
            warn.accept("could not rebuild the report for " + id + ": " + e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ ticket links, notes

    /** Staff delete an incident from the panel: the whole folder goes. Fixes keep their count (the incident link just stops working). */
    public void deleteIncident(String id) {
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        if (!store.deleteIncident(id)) throw new Refused("Could not delete the incident (disk problem; see the server log).");
    }

    public int fixUsesSince(long fromMs) { FixStore fs = fixes; return fs == null ? 0 : fs.usesSince(fromMs); }

    public void setStatus(String id, String status, String by) { store.setStatus(id, status, by, clock.getAsLong()); }

    public void saveRule(JsonObject rule) { staffRules.save(rule); }
    public void deleteRule(String id) { staffRules.delete(id); }
    public void disableRule(String id, boolean disabled) { staffRules.setDisabled(id, disabled); }

    /** Runs one not-yet-saved rule over a sample text; nothing is stored. */
    public JsonObject testRule(JsonObject rule, String sample) {
        String rid = rule.has("id") && rule.get("id").isJsonPrimitive() ? rule.get("id").getAsString() : "";
        JsonObject r = StaffRules.validate(rule, staffRules.base(rid));
        JsonObject root = new JsonObject();
        JsonArray a = new JsonArray(); a.add(r); root.add("rules", a);
        RuleSet rs = RuleSet.fromJson(root.toString(), "rule");
        String text = Text.tail(sample == null ? "" : sample, 200_000);
        acquire();
        try {
            return result("test", new Analyzer(rs).analyze(text, "sample", false));
        } finally {
            slot.release();
        }
    }

    /** Rules the analyzer currently uses (built-in plus the staff file), for the panel's Rules page. */
    public JsonObject rulesJson() {
        RuleSet rs = RuleSet.load(rulesFile);
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (var r : rs.rules()) {
            JsonObject x = new JsonObject();
            x.addProperty("id", r.id); x.addProperty("severity", r.severity); x.addProperty("role", r.role.name().toLowerCase());
            x.addProperty("title", r.title); x.addProperty("explanation", r.explanation); x.addProperty("action", r.action);
            x.addProperty("match", r.match.pattern()); x.addProperty("scope", r.scope.name().toLowerCase());
            x.addProperty("ignoreCase", (r.match.flags() & java.util.regex.Pattern.CASE_INSENSITIVE) != 0);
            if (r.appliesToLog != r.appliesToCrashReport) { JsonArray ap = new JsonArray(); ap.add(r.appliesToLog ? "log" : "crash-report"); x.add("applies", ap); }
            x.addProperty("appliesTo", (r.appliesToLog ? "log" : "") + (r.appliesToLog && r.appliesToCrashReport ? " + " : "") + (r.appliesToCrashReport ? "crash report" : ""));
            a.add(x);
        }
        o.add("rules", a);
        JsonArray bi = new JsonArray();
        for (String id : StaffRules.builtinIds()) bi.add(id);
        o.add("builtinIds", bi);
        JsonArray pr = new JsonArray();
        for (String p : rs.problems()) pr.add(p);
        o.add("problems", pr);
        o.addProperty("file", rulesFile.getFileName().toString());
        JsonObject snap = staffRules.snapshot();
        for (String k : snap.keySet()) o.add(k, snap.get(k));
        return o;
    }

    public void addLink(String id, String url, String by) { store.addLink(id, url, by, clock.getAsLong()); rebuildReport(id); }

    public void removeLink(String id, String url) {
        if (!store.removeLink(id, url)) throw new Refused("That link was not on the incident.");
        rebuildReport(id);
    }

    /** Stores the player's parsed session report (see SessionInfo) and rebuilds the report. */
    public void setSession(String id, JsonObject session) { store.writeSession(id, session); rebuildReport(id); }

    public void addNote(String id, String by, String text) { store.addNote(id, by, text, clock.getAsLong()); rebuildReport(id); }

    public void editNote(String id, String noteId, String text, String by) { store.editNote(id, noteId, text, by, clock.getAsLong()); rebuildReport(id); }

    public void deleteNote(String id, String noteId) {
        if (!store.deleteNote(id, noteId)) throw new Refused("That note no longer exists.");
        rebuildReport(id);
    }

    // ------------------------------------------------------------------ attached logs

    /** Analyzes first (so a busy analyzer leaves nothing half-done), then stores the log and its result, then rebuilds the report. */
    public void addLogText(String id, String name, String text, String by, String source) {
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        if (text == null || text.isBlank()) throw new Refused("That log is empty.");
        boolean cut = text.length() > IncidentStore.MAX_LOG_CHARS;
        String body = cut ? Text.tail(text, IncidentStore.MAX_LOG_CHARS) : text;
        addLogBody(id, Text.label(name, "pasted.log"), body, by, source, cut);
    }

    /**
     * Attaches the last {@code lines} lines of logs/latest.log to the incident, with IP addresses and home-folder user names
     * removed, and analyzes them. Called on the writer thread when an incident is recorded. Never throws.
     */
    public void attachServerLogTail(String id, int lines) {
        if (lines <= 0) return;
        try {
            Path file = gameDir.resolve("logs").resolve("latest.log");
            if (!Files.isRegularFile(file)) return;
            String raw;
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(file.toFile(), "r")) {
                long len = f.length();
                int n = (int) Math.min(len, 256 * 1024L);
                byte[] buf = new byte[n];
                f.seek(len - n);
                f.readFully(buf);
                raw = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            }
            String[] all = raw.split("\\r?\\n", -1);
            int end = all.length;
            while (end > 0 && all[end - 1].isEmpty()) end--;
            int start = Math.max(0, end - lines);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                String l = all[i];
                if (i == start && start == 0 && raw.length() >= 256 * 1024) continue; // first line may be cut off
                String c = com.fjornlabs.crashforensics.core.Redactor.clean(l, 2000);
                if (!l.isEmpty() && Character.isWhitespace(l.charAt(0))) c = "\t" + c;
                sb.append(c).append('\n');
            }
            if (sb.length() == 0) return;
            addLogBody(id, "server-latest-" + lines + "-lines.log", sb.toString(), "server", "server log", false);
        } catch (IOException | RuntimeException e) {
            warn.accept("could not attach the server log to " + id + ": " + e.getClass().getSimpleName());
        }
    }

    public void addLogUrl(String id, String link, String by) {
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        LogFetcher.Fetched f = fetcher.fetch(link);
        addLogBody(id, f.name(), f.text(), by, f.source(), f.truncated());
    }

    private void addLogBody(String id, String name, String body, String by, String source, boolean cut) {
        Report r = analyze(body, name, cut);
        IncidentStore.LogInfo info = store.addLog(id, name, body, by, source, cut, clock.getAsLong());
        putAnalysis(id, info, r);
        rebuildReport(id);
    }

    /** Analyzes an attached log again with the current rules (and their staff notes), replacing its old result. */
    public void reanalyzeLog(String id, String file) {
        IncidentStore.LogInfo info = store.logs(id).stream().filter(l -> l.file().equals(file)).findFirst()
                .orElseThrow(() -> new Refused("That log is not attached to the incident."));
        String body = store.readLog(id, file);
        if (body == null) throw new Refused("That log's file is missing.");
        putAnalysis(id, info, analyze(body, info.name(), info.truncated()));
        rebuildReport(id);
    }

    /** Adds or replaces the analysis entry of one log (read-modify-write of analysis.json, one at a time). */
    private void putAnalysis(String id, IncidentStore.LogInfo info, Report r) {
        JsonObject entry = new JsonObject();
        entry.addProperty("file", info.file());
        entry.addProperty("name", info.name());
        entry.addProperty("atMs", info.atMs());
        entry.addProperty("analyzedMs", clock.getAsLong());
        entry.add("report", reportJson(r));
        synchronized (analysisLock) {
            JsonArray all = store.readAnalysis(id), out = new JsonArray();
            boolean replaced = false;
            for (var e : all) {
                if (e.isJsonObject() && e.getAsJsonObject().get("file") != null && info.file().equals(e.getAsJsonObject().get("file").getAsString())) {
                    if (!replaced) out.add(entry);
                    replaced = true;
                } else out.add(e);
            }
            if (!replaced) out.add(entry);
            store.writeAnalysis(id, out);
        }
    }

    /** The stored text of an attached log, for download. Refused if that log is not attached to the incident. */
    public String logText(String id, String file) {
        String t = store.readLog(id, file);
        if (t == null) throw new Refused("That log is not attached to the incident.");
        return t;
    }

    public void removeLog(String id, String file) {
        if (!store.removeLog(id, file)) throw new Refused("That log was not on the incident.");
        rebuildReport(id);
    }

    // ------------------------------------------------------------------ standalone analysis (nothing is stored)

    public JsonObject analyzeText(String text, String name) {
        if (text == null || text.isBlank()) throw new Refused("Paste some log text first.");
        boolean cut = text.length() > IncidentStore.MAX_LOG_CHARS;
        String label = Text.label(name, "pasted.log");
        return result(label, analyze(cut ? Text.tail(text, IncidentStore.MAX_LOG_CHARS) : text, label, cut));
    }

    public JsonObject analyzeUrl(String link) {
        LogFetcher.Fetched f = fetcher.fetch(link);
        return result(f.name(), analyze(f.text(), f.name(), f.truncated()));
    }

    /** kind is "latest" (logs/latest.log) or "crash" (the newest file in crash-reports/). */
    public JsonObject analyzeServer(String kind) {
        Path file;
        if ("latest".equals(kind)) file = gameDir.resolve("logs").resolve("latest.log");
        else if ("crash".equals(kind)) file = newestCrashReport().orElse(null);
        else throw new Refused("Unknown source.");
        if (file == null || !Files.isRegularFile(file)) throw new Refused("latest".equals(kind) ? "There is no logs/latest.log on this server." : "There are no crash reports on this server.");
        acquire();
        try {
            return result(file.getFileName().toString(), new Analyzer(RuleSet.load(rulesFile)).analyzeFile(file));
        } catch (IOException e) {
            throw new Refused("Could not read " + file.getFileName() + ".");
        } finally {
            slot.release();
        }
    }

    private Optional<Path> newestCrashReport() {
        Path dir = gameDir.resolve("crash-reports");
        if (!Files.isDirectory(dir)) return Optional.empty();
        try (Stream<Path> st = Files.list(dir)) {
            return st.filter(f -> f.getFileName().toString().endsWith(".txt") && Files.isRegularFile(f))
                    .max(Comparator.comparingLong(f -> { try { return Files.getLastModifiedTime(f).toMillis(); } catch (IOException e) { return 0L; } }));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private JsonObject result(String name, Report r) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.add("report", reportJson(r));
        return o;
    }

    private Report analyze(String text, String label, boolean truncated) {
        acquire();
        try {
            return new Analyzer(RuleSet.load(rulesFile)).analyze(text, label, truncated);
        } finally {
            slot.release();
        }
    }

    private void acquire() {
        try {
            if (!slot.tryAcquire(5, TimeUnit.SECONDS)) throw new Refused("Another analysis is running. Try again in a moment.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted. Try again.");
        }
    }

    private static JsonObject reportJson(Report r) { return JsonParser.parseString(r.toJson()).getAsJsonObject(); }

    // ------------------------------------------------------------------ json for the API

    public static JsonArray linksJson(List<IncidentStore.Link> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.Link l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("url", l.url()); o.addProperty("addedBy", l.addedBy()); o.addProperty("atMs", l.atMs());
            a.add(o);
        }
        return a;
    }

    public static JsonArray notesJson(List<IncidentStore.Note> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.Note n : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", n.id()); o.addProperty("author", n.author()); o.addProperty("createdMs", n.createdMs());
            o.addProperty("editedMs", n.editedMs()); o.addProperty("editedBy", n.editedBy()); o.addProperty("text", n.text());
            a.add(o);
        }
        return a;
    }

    public static JsonArray logsJson(List<IncidentStore.LogInfo> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.LogInfo l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("file", l.file()); o.addProperty("name", l.name()); o.addProperty("addedBy", l.addedBy()); o.addProperty("atMs", l.atMs());
            o.addProperty("chars", l.chars()); o.addProperty("truncated", l.truncated()); o.addProperty("source", l.source());
            a.add(o);
        }
        return a;
    }
}
