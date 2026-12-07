package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.analyzer.Analyzer;
import com.fjornlabs.crashforensics.analyzer.Report;
import com.fjornlabs.crashforensics.analyzer.RuleSet;
import com.fjornlabs.crashforensics.core.IncidentCode;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.Redactor;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Everything about incidents, in one place: notes, ticket links, status, attached logs (upload, paste, link) and their
 * analysis, the game session, fixes, similar incidents, the combined timeline, bug reports, log search, watch words,
 * the archive, and the standalone "analyze this and throw it away" tool. Used by the panel, commands and Discord.
 * Every change rebuilds the incident's report.html.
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
        this.store = store;
        this.rulesFile = rulesFile;
        this.staffRules = new StaffRules(rulesFile);
        this.gameDir = gameDir;
        this.suspectsJson = suspectsJson;
        this.clock = clock;
        this.warn = warn;
        this.fetcher = fetcher;
    }

    public IncidentStore store() {
        return store;
    }

    private volatile ModInventory mods;

    private volatile Map<String, String> issueTrackers = Map.of();

    /** Each server mod's issue tracker (mod id -> https address), from its mods.toml. */
    public void setIssueTrackers(Map<String, String> m) {
        issueTrackers = Map.copyOf(m);
    }

    public void setModInventory(ModInventory m) {
        this.mods = m;
    }

    private volatile FixStore fixes;
    private volatile WatchWords watch;
    private volatile Consumer<WatchWords.Hit> watchListener = h -> {
    };

    public void setWatchWords(WatchWords w, Consumer<WatchWords.Hit> listener) {
        this.watch = w;
        this.watchListener = listener == null ? h -> {
        } : listener;
    }

    public WatchWords watchWords() {
        return watch;
    }

    public void setFixStore(FixStore f) {
        this.fixes = f;
    }

    // ------------------------------------------------------------------ known fixes

    /**
     * Something a fix can belong to: a finding's rule ("rule:id") or a mod ("mod:id"). role: root, fallout, info or diff.
     */
    public record FixTarget(String key, String label, String role) {
    }

    /**
     * What this incident's fixes can be attached to: the rules that matched its logs, the mods they blame, and the player's mod differences.
     */
    public List<FixTarget> fixTargets(String id) {
        Map<String, FixTarget> out = new LinkedHashMap<>();
        // rules that describe every crash (summary, thread, system) would make a fix match everything
        Set<String> generic = new HashSet<>();
        for (var r : RuleSet.load(rulesFile).rules()) if (r.generic) generic.add(r.id);
        for (String part : new String[]{"root", "fallout", "info"}) {
            for (JsonElement e : store.readAnalysis(id)) {
                if (!(e instanceof JsonObject a) || !(a.get("report") instanceof JsonObject rep) || !(rep.get(part) instanceof JsonArray list))
                    continue;
                for (JsonElement x : list) {
                    if (!(x instanceof JsonObject f) || f.get("rule") == null || out.size() >= 40) continue;
                    String rule = f.get("rule").getAsString(), title = f.has("title") ? Text.note(f.get("title").getAsString(), 120) : rule;
                    if (generic.contains(rule) || !FixStore.TARGET.matcher("rule:" + rule).matches()) continue;
                    out.putIfAbsent("rule:" + rule, new FixTarget("rule:" + rule, title, part));
                    String mod = part.equals("info") ? null : ModSuspects.modOf(f);
                    if (mod != null)
                        out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " (named in: " + title + ")", part));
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
                            if (out.size() < 40 && FixStore.TARGET.matcher("mod:" + mod).matches())
                                out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " is missing on the player's game", "diff"));
                        }
                        if (d.get("differentVersion") instanceof JsonArray dv) for (JsonElement m : dv) {
                            if (!(m instanceof JsonObject o) || !o.has("id")) continue;
                            String mod = o.get("id").getAsString();
                            if (out.size() < 40 && FixStore.TARGET.matcher("mod:" + mod).matches())
                                out.putIfAbsent("mod:" + mod, new FixTarget("mod:" + mod, "Mod " + mod + " has a different version on the player's game", "diff"));
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        // words and phrases staff attached to fixes that appear in this incident's text
        FixStore fs = fixes;
        String said = incidentText(id);
        if (fs != null && !said.isEmpty())
            for (String w : fs.words())
                if (out.size() < 60 && FixStore.textHas(said, w))
                    out.putIfAbsent("word:" + w, new FixTarget("word:" + w, "The text says \"" + w + "\"", "word"));
        return new ArrayList<>(out.values());
    }

    /**
     * What words in fixes are matched against: the incident's description (a player's bug report text, the disconnect
     * reason, what the crash said) and what the player(s) did before it ("ran /forensics panel", "placed create:drill").
     * One line each. "" when it cannot be read.
     */
    public String incidentText(String id) {
        try {
            String t = store.readIncident(id);
            if (t == null) return "";
            JsonObject inc = JsonParser.parseString(t).getAsJsonObject();
            StringBuilder b = new StringBuilder();
            if (inc.has("reason") && inc.get("reason").isJsonPrimitive()) b.append(inc.get("reason").getAsString()).append('\n');
            if (inc.get("trail") instanceof JsonObject tr && tr.get("actions") instanceof JsonArray acts) actionLines(acts, b);
            if (inc.get("playerActions") instanceof JsonObject pa)
                for (var e : pa.entrySet()) if (e.getValue() instanceof JsonArray acts) actionLines(acts, b);
            return b.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static void actionLines(JsonArray acts, StringBuilder b) {
        for (JsonElement a : acts)
            if (a instanceof JsonObject o && o.has("text") && o.get("text").isJsonPrimitive()) b.append(o.get("text").getAsString()).append('\n');
    }

    public JsonObject archiveJson() {
        return store.archiveJson();
    }

    public byte[] archiveZip(String id) {
        return store.archiveZip(id);
    }

    // ------------------------------------------------------------------ combined timeline

    /**
     * The time hints stored with a client log's source: "[zone=Europe/Berlin skew=1200]".
     */
    private static final Pattern LOG_TIME_TAG = Pattern.compile("\\[zone=([^ \\]]*) skew=(-?\\d{1,12})\\]");
    private static final Pattern TS_FULL = Pattern.compile("^\\[(\\d{2})([A-Za-z]{3})(\\d{4}) (\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{3}))?\\]");
    private static final Pattern TS_TIME = Pattern.compile("^\\[(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{3}))?\\]");
    private static final Pattern CRASH_TIME = Pattern.compile("(?m)^Time: (\\d{4})-(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})");
    private static final Pattern INTERESTING = Pattern.compile(
            "/(WARN|ERROR|FATAL)\\]|joined the game|left the game|lost connection|Disconnected|Stopping server|Can't keep up|Connecting to|Exception|Encountered an unexpected|Watchdog");
    private static final String[] MONTHS = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};

    /**
     * One time-sorted list from every source of an incident, from 10 minutes before it to 3 minutes after: the incident,
     * the crash report's time, the game session, and the important log lines (warnings, errors, joins/leaves, lost
     * connections, lag, stops). Log and crash report times are local times: the server's are read in the server's time
     * zone, the player's (client logs, client crash reports) in the time zone their game sent, so the order is right even
     * when player and server are in different zones. Times without a date get the incident's date in that zone. At most
     * 250 events.
     */
    public JsonObject timelineJson(String id) {
        JsonObject d = detail(id);
        JsonObject inc = d.getAsJsonObject("incident");
        long t0;
        try {
            t0 = Instant.parse(inc.get("time").getAsString()).toEpochMilli();
        } catch (RuntimeException e) {
            throw new Refused("This incident has no time.");
        }
        ZoneId serverZone = ZoneId.systemDefault();
        String clientTz = d.get("session") instanceof JsonObject sv && sv.has("timeZone") ? SessionInfo.zoneId(sv.get("timeZone").getAsString()) : null;
        ZoneId clientZone = clientTz == null ? null : ZoneId.of(clientTz);
        boolean clientLogs = false;
        long from = t0 - 10 * 60_000L, to = t0 + 3 * 60_000L;
        List<JsonObject> events = new ArrayList<>();
        BiConsumer<Long, String[]> add = (ms, s) -> {
            if (ms < from || ms > to || events.size() >= 2000) return;
            JsonObject e = new JsonObject();
            e.addProperty("ms", ms);
            e.addProperty("source", s[0]);
            e.addProperty("level", s[1]);
            e.addProperty("text", Text.note(s[2], 300));
            events.add(e);
        };
        add.accept(t0, new String[]{"server", "incident", "Incident recorded: " + (inc.has("reason") ? inc.get("reason").getAsString() : "")});
        if (d.get("session") instanceof JsonObject s && s.get("rows") instanceof JsonArray rows)
            for (JsonElement r : rows) {
                JsonObject ro = r.getAsJsonObject();
                if (ro.has("ms"))
                    add.accept(ro.get("ms").getAsLong(), new String[]{"session", "info", ro.get("label").getAsString() + " (player's game)"});
            }
        for (IncidentStore.LogInfo l : store.logs(id)) {
            String text = store.readLog(id, l.file());
            if (text == null) continue;
            String name = l.name();
            boolean fromClient = name.startsWith("client") || l.addedBy().startsWith("client (");
            String source = (name.contains("crash-report") || name.contains("hs_err") ? "crash report" : "log");
            source = (fromClient ? "client " : name.startsWith("server") ? "server " : "") + source;
            if (fromClient) clientLogs = true;
            // a player's times are in the player's zone (if their game told us), everything else in the server's;
            // each client log may carry its own zone and clock error ("[zone=Europe/Berlin skew=1200]"), several players' logs can sit on one incident
            ZoneId zone = fromClient && clientZone != null ? clientZone : serverZone;
            long skew = 0;
            if (fromClient && l.source() != null) {
                Matcher zt = LOG_TIME_TAG.matcher(l.source());
                if (zt.find()) {
                    String z = SessionInfo.zoneId(zt.group(1));
                    if (z != null) zone = ZoneId.of(z);
                    try {
                        skew = Long.parseLong(zt.group(2));
                    } catch (RuntimeException ignored) {
                    }
                }
                String who = l.addedBy().startsWith("client (") ? l.addedBy().substring(8, l.addedBy().length() - 1) : "";
                if (!who.isEmpty() && name.startsWith("client-" + who + "-")) source = source + " (" + who + ")";
            }
            final long clockFix = skew;
            LocalDate day = Instant.ofEpochMilli(t0).atZone(zone).toLocalDate();
            if (source.endsWith("crash report")) {
                Matcher m = CRASH_TIME.matcher(text);
                if (m.find()) {
                    long ms = LocalDateTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                            Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6))).atZone(zone).toInstant().toEpochMilli();
                    Matcher dm = Pattern.compile("(?m)^Description: (.+)$").matcher(text);
                    add.accept(ms + clockFix, new String[]{source, "error", "Crash report written: " + (dm.find() ? dm.group(1) : name)});
                }
                continue;
            }
            int n = 0;
            for (String line : text.split("\\r?\\n")) {
                if (++n > 200_000) break;
                if (!INTERESTING.matcher(line).find()) continue;
                long ms = lineTime(line, day, zone, t0);
                if (ms < 0) continue;
                ms += clockFix;
                String level = line.contains("/ERROR]") || line.contains("/FATAL]") ? "error" : line.contains("/WARN]") ? "warn" : "info";
                add.accept(ms, new String[]{source, level, line.replaceFirst("^\\[[^\\]]*\\] ?", "")});
            }
        }
        events.sort(Comparator.comparingLong(e -> e.get("ms").getAsLong()));
        JsonArray out = new JsonArray();
        for (JsonObject e : events.subList(0, Math.min(250, events.size()))) out.add(e);
        JsonObject o = new JsonObject();
        o.add("events", out);
        o.addProperty("incidentMs", t0);
        o.addProperty("serverZone", serverZone.getId());
        if (clientTz != null) o.addProperty("clientZone", clientTz);
        o.addProperty("clientLogs", clientLogs);
        o.addProperty("more", events.size() > 250);
        return o;
    }

    /**
     * A log line's time, or -1. Lines with only a time get the incident's day, shifted by a day if that is closer to the incident.
     */
    private static long lineTime(String line, LocalDate day, ZoneId zone, long t0) {
        try {
            Matcher f = TS_FULL.matcher(line);
            if (f.find()) {
                int mon = Arrays.asList(MONTHS).indexOf(f.group(2).toLowerCase(Locale.ROOT)) + 1;
                if (mon <= 0) return -1;
                return LocalDateTime.of(Integer.parseInt(f.group(3)), mon, Integer.parseInt(f.group(1)), Integer.parseInt(f.group(4)), Integer.parseInt(f.group(5)),
                        Integer.parseInt(f.group(6)), f.group(7) == null ? 0 : Integer.parseInt(f.group(7)) * 1_000_000).atZone(zone).toInstant().toEpochMilli();
            }
            Matcher m = TS_TIME.matcher(line);
            if (!m.find()) return -1;
            LocalTime lt = LocalTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), m.group(4) == null ? 0 : Integer.parseInt(m.group(4)) * 1_000_000);
            long ms = day.atTime(lt).atZone(zone).toInstant().toEpochMilli();
            if (ms - t0 > 12 * 3_600_000L) ms -= 86_400_000L;
            else if (t0 - ms > 12 * 3_600_000L) ms += 86_400_000L;
            return ms;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ search inside logs

    /**
     * Plain-text, case-insensitive search through the attached logs of the newest 500 incidents. At most 5 lines per
     * incident and 200 in total are returned; stops after 3 seconds. The query is never used as a regular expression.
     */
    public JsonObject searchLogs(List<IncidentView> views, String query) {
        String q = query == null ? "" : query.strip();
        if (q.length() < 3 || q.length() > 100) throw new Refused("Search for 3 to 100 characters.");
        String needle = q.toLowerCase(Locale.ROOT);
        long deadline = System.nanoTime() + 3_000_000_000L;
        List<IncidentView> recent = views.stream().sorted(Comparator.comparingLong(IncidentView::timeMs).reversed()).limit(500).toList();
        JsonArray hits = new JsonArray();
        int incidentsHit = 0, linesHit = 0, searched = 0;
        boolean stopped = false;
        for (IncidentView v : recent) {
            if (System.nanoTime() > deadline) {
                stopped = true;
                break;
            }
            if (!store.exists(v.id())) continue;
            searched++;
            int here = 0;
            for (IncidentStore.LogInfo l : store.logs(v.id())) {
                String text = store.readLog(v.id(), l.file());
                if (text == null || !text.toLowerCase(Locale.ROOT).contains(needle)) continue;
                String[] lines = text.split("\\r?\\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    if (!lines[i].toLowerCase(Locale.ROOT).contains(needle)) continue;
                    linesHit++;
                    if (here < 5 && hits.size() < 200) {
                        JsonObject h = new JsonObject();
                        h.addProperty("id", v.id());
                        h.addProperty("name", v.name());
                        h.addProperty("category", v.category());
                        h.addProperty("timeMs", v.timeMs());
                        h.addProperty("log", l.name());
                        h.addProperty("line", i + 1);
                        h.addProperty("text", Text.note(lines[i].strip(), 300));
                        hits.add(h);
                    }
                    here++;
                }
            }
            if (here > 0) incidentsHit++;
        }
        JsonObject o = new JsonObject();
        o.add("hits", hits);
        o.addProperty("incidents", incidentsHit);
        o.addProperty("lines", linesHit);
        o.addProperty("searched", searched);
        o.addProperty("stopped", stopped);
        return o;
    }

    // ------------------------------------------------------------------ bug report for mod authors

    private BugReport.Input bugReportInput(String id) {
        JsonObject d = detail(id);
        Map<String, String> logs = new LinkedHashMap<>();
        for (IncidentStore.LogInfo l : store.logs(id)) {
            String t = store.readLog(id, l.file());
            if (t != null) logs.put(l.name(), t);
        }
        Map<String, String> modList = null;
        String source = "server's mods";
        ModInventory mi = mods;
        JsonObject inc = d.getAsJsonObject("incident");
        if (mi != null && inc.get("player") instanceof JsonObject p && p.has("name") && !"server".equals(inc.has("category") ? inc.get("category").getAsString() : "")) {
            modList = mi.clientMods(p.get("name").getAsString());
            if (modList != null) source = "the player's game";
        }
        if (modList == null && mi != null) {
            modList = new TreeMap<>(mi.serverMods());
            source = "server's mods";
        }
        if (modList == null) modList = Map.of();
        return new BugReport.Input(id, d, logs, modList, source);
    }

    /**
     * Ready-to-paste issue text (Markdown) for a mod's issue tracker; personal details removed.
     */
    public String bugReportMarkdown(String id) {
        return BugReport.markdown(bugReportInput(id));
    }

    /**
     * issue.md, the attached logs and the mod list in one zip; personal details removed.
     */
    public byte[] bugReportZip(String id) {
        try {
            return BugReport.zip(bugReportInput(id));
        } catch (IOException e) {
            throw new Refused("Could not build the zip.");
        }
    }

    // ------------------------------------------------------------------ similar incidents

    private volatile Set<String> genericCache = null;
    private volatile long genericAt = 0;

    /**
     * Ids of rules marked generic (they describe every crash); re-read at most every 30 s.
     */
    private Set<String> genericRules() {
        long now = System.currentTimeMillis();
        Set<String> g = genericCache;
        if (g != null && now - genericAt < 30_000) return g;
        Set<String> out = new HashSet<>();
        for (var r : RuleSet.load(rulesFile).rules()) if (r.generic) out.add(r.id);
        genericCache = out;
        genericAt = now;
        return out;
    }

    /**
     * What an incident's cause looks like: its probable-cause and knock-on rules (not generic ones) and the mods they blame, with titles.
     */
    private record CachedCauses(int logs, int analysisRank, Map<String, String> causes) {
    }

    private final Map<String, CachedCauses> causeCache = new ConcurrentHashMap<>();

    /**
     * The probable causes and knock-on effects (rule:x, mod:x -> title) of each incident; cached until its logs change.
     */
    public Map<String, Map<String, String>> causesFor(List<IncidentView> views) {
        Set<String> generic = genericRules();
        Map<String, Map<String, String>> out = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (var v : views) {
            if ("report".equals(v.category()) || out.size() >= 600) continue;
            seen.add(v.id());
            try {
                int logs = store.counts(v.id()).logs(), rank = store.analysisRank(v.id());
                CachedCauses c = causeCache.get(v.id());
                if (c == null || c.logs() != logs || c.analysisRank() != rank) {
                    c = new CachedCauses(logs, rank, causeKeys(v.id(), generic));
                    causeCache.put(v.id(), c);
                }
                if (!c.causes().isEmpty()) out.put(v.id(), c.causes());
            } catch (RuntimeException ignored) {
            }
        }
        causeCache.keySet().retainAll(seen);
        return out;
    }

    private Map<String, String> causeKeys(String id, Set<String> generic) {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonElement e : store.readAnalysis(id)) {
            if (!(e instanceof JsonObject a) || !(a.get("report") instanceof JsonObject rep)) continue;
            for (String part : new String[]{"root", "fallout"}) {
                if (!(rep.get(part) instanceof JsonArray list)) continue;
                for (JsonElement x : list) {
                    if (!(x instanceof JsonObject f) || f.get("rule") == null) continue;
                    String rule = f.get("rule").getAsString();
                    if (generic.contains(rule)) continue;
                    String title = f.has("title") ? Text.note(f.get("title").getAsString(), 120) : rule;
                    out.putIfAbsent("rule:" + rule, title);
                    String mod = ModSuspects.modOf(f);
                    if (mod != null) out.putIfAbsent("mod:" + mod, "Mod " + mod);
                }
            }
        }
        return out;
    }

    /**
     * For the digest: the probable causes (not generic rules) and blamed mods of these incidents, most common first (5 each).
     */
    public JsonObject causeCounts(List<String> ids) {
        Set<String> generic = genericRules();
        Map<String, Integer> rules = new HashMap<>(), mods = new HashMap<>();
        Map<String, String> titles = new HashMap<>();
        for (String id : ids.subList(Math.max(0, ids.size() - 500), ids.size())) {
            for (var e : causeKeys(id, generic).entrySet()) {
                if (e.getKey().startsWith("mod:")) mods.merge(e.getKey().substring(4), 1, Integer::sum);
                else {
                    rules.merge(e.getKey(), 1, Integer::sum);
                    titles.putIfAbsent(e.getKey(), e.getValue());
                }
            }
        }
        JsonObject o = new JsonObject();
        JsonArray r = new JsonArray(), m = new JsonArray();
        rules.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(5).forEach(e -> {
            JsonObject j = new JsonObject();
            j.addProperty("title", titles.get(e.getKey()));
            j.addProperty("rule", e.getKey().substring(5));
            j.addProperty("count", e.getValue());
            r.add(j);
        });
        mods.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(5).forEach(e -> {
            JsonObject j = new JsonObject();
            j.addProperty("mod", e.getKey());
            j.addProperty("count", e.getValue());
            m.add(j);
        });
        o.add("rules", r);
        o.add("mods", m);
        return o;
    }

    /**
     * Other incidents (the newest 300) that share a probable cause, knock-on effect or blamed mod with this one, most shared
     * first: when, who, status, what they share and the fix recorded on them.
     */
    public JsonArray similarJson(String id) {
        JsonArray out = new JsonArray();
        Set<String> generic = genericRules();
        Map<String, String> mine = causeKeys(id, generic);
        if (mine.isEmpty()) return out;
        record Hit(String id, List<String> shared) {
        }
        List<Hit> hits = new ArrayList<>();
        List<String> ids = new ArrayList<>(store.ids());
        ids.sort(Comparator.reverseOrder());   // ids start with the UTC time, so this is newest first
        for (String other : ids.subList(0, Math.min(300, ids.size()))) {
            if (other.equals(id)) continue;
            Map<String, String> theirs = causeKeys(other, generic);
            List<String> shared = new ArrayList<>();
            for (var k : mine.entrySet()) if (theirs.containsKey(k.getKey())) shared.add(k.getValue());
            if (!shared.isEmpty()) hits.add(new Hit(other, shared));
        }
        hits.sort(Comparator.comparingInt((Hit h) -> -h.shared().size()));
        FixStore fs = fixes;
        for (Hit h : hits.subList(0, Math.min(8, hits.size()))) {
            JsonObject o = new JsonObject();
            o.addProperty("id", h.id());
            try {
                JsonObject inc = JsonParser.parseString(store.readIncident(h.id())).getAsJsonObject();
                o.addProperty("time", inc.has("time") ? inc.get("time").getAsString() : "");
                o.addProperty("category", inc.has("category") ? inc.get("category").getAsString() : "");
                o.addProperty("name", inc.get("player") instanceof JsonObject p && p.has("name") ? p.get("name").getAsString() : "");
            } catch (RuntimeException e) {
                continue;
            }
            o.addProperty("status", store.status(h.id()));
            JsonArray sh = new JsonArray();
            h.shared().forEach(sh::add);
            o.add("shared", sh);
            JsonArray fx = new JsonArray();
            if (fs != null) fs.usedOn(h.id()).forEach(fx::add);
            o.add("fixes", fx);
            out.add(o);
        }
        return out;
    }

    /**
     * The fixes for this incident: the ones recorded on it first, then those suggested by its findings and mods.
     */
    private List<FixStore.Fix> fixesFor(FixStore fs, String id, Collection<String> keys) {
        LinkedHashMap<String, FixStore.Fix> out = new LinkedHashMap<>();
        for (FixStore.Fix f : fs.forIncident(id)) out.put(f.id(), f);
        for (FixStore.Fix f : fs.forTargets(keys)) out.putIfAbsent(f.id(), f);
        return new ArrayList<>(out.values());
    }

    /**
     * Records what fixed this incident. Targets must be ones this incident actually has.
     */
    public void addFix(String id, String text, boolean tellPlayers, List<String> targets, String by) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        Set<String> allowed = new HashSet<>();
        for (FixTarget t : fixTargets(id)) allowed.add(t.key());
        // new words: they must be in this incident's text, or the fix would not even match the incident it fixed
        String said = incidentText(id);
        List<String> missing = new ArrayList<>();
        for (String t : targets) {
            if (!t.startsWith("word:") || allowed.contains(t)) continue;
            String k = FixStore.wordTarget(t.substring(5));
            if (k == null) throw new Refused("\"" + Text.note(t.substring(5), 60) + "\" cannot be used: 2 to 60 letters, digits, spaces or / : _ . - characters.");
            if (FixStore.textHas(said, k.substring(5))) allowed.add(k);
            else missing.add(k.substring(5));
        }
        if (!missing.isEmpty())
            throw new Refused("Not in this " + ("report".equals(category(id)) ? "bug report" : "incident") + "'s text or in what the player did: " + String.join(", ", missing) + ".");
        List<String> ok = targets.stream().map(t -> t.startsWith("word:") ? FixStore.wordTarget(t.substring(5)) : t).filter(t -> t != null && allowed.contains(t)).distinct().toList();
        fs.add(text, tellPlayers, ok, id, by, clock.getAsLong());
    }

    /**
     * "This suggested fix worked here": counts an existing fix for this incident. Only fixes that match this incident.
     */
    public void confirmFix(String id, String fixId, String by) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        List<String> keys = fixTargets(id).stream().map(FixTarget::key).toList();
        if (fixesFor(fs, id, keys).stream().noneMatch(f -> f.id().equals(fixId)))
            throw new Refused("That fix is not suggested for this incident.");
        fs.confirm(fixId, id, by, clock.getAsLong());
        if (!"resolved".equals(store.status(id)))
            setStatus(id, "resolved", by);   // the fix worked, so the incident is solved
    }

    /**
     * Crash reports that no rule explains (no probable cause and no knock-on finding; deliberate F3 + C crashes left out),
     * grouped by their exception line with numbers blanked out. Newest incidents first, at most 500 looked at.
     */
    public JsonObject unmatchedJson(List<IncidentView> views) {
        Map<String, JsonObject> groups = new LinkedHashMap<>();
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
                String key = shown.replaceAll("0x[0-9a-fA-F]+|\\d+", "#").toLowerCase(Locale.ROOT);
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

    private static int size(JsonObject o, String k) {
        return o.get(k) instanceof JsonArray a ? a.size() : 0;
    }

    /**
     * /lastcrash: the crash date and a fix marked "tell players", if there is one. Nothing from the logs.
     */
    public List<String> lastCrashLines(String id) {
        List<String> out = new ArrayList<>();
        String text = store.readIncident(id);
        if (text == null) return out;
        JsonObject inc;
        try {
            inc = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            return out;
        }
        String t = inc.has("time") ? inc.get("time").getAsString() : "";
        String when = t.length() >= 16 ? t.substring(0, 10) + " " + t.substring(11, 16) + " UTC" : "unknown time";
        // Only the date and a staff-written fix go to the player, never text from the logs.
        out.add("Your last crash: " + when + ", incident " + IncidentCode.of(id) + ". Give this ID to staff if you ask for help, for example in a Discord ticket.");
        FixStore fs = fixes;
        FixStore.Fix fix = null;
        if (fs != null) {
            List<String> keys = fixTargets(id).stream().map(FixTarget::key).toList();
            fix = fixesFor(fs, id, keys).stream().filter(FixStore.Fix::tellPlayers).findFirst().orElse(null);
        }
        if (fix != null)
            out.add("What fixed this before" + (fix.count() > 1 ? " (" + fix.count() + " times)" : "") + ": " + fix.text());
        else out.add("There is no known fix for it yet. Staff can look into it.");
        out.replaceAll(s -> s.replace("\u00a7", "").replace('\n', ' '));
        return out;
    }

    /**
     * All fixes for the panel's Fixes tab, with readable names for their targets.
     */
    public JsonObject fixesJson() {
        JsonObject o = new JsonObject();
        JsonArray out = new JsonArray();
        FixStore fs = fixes;
        if (fs != null) {
            Map<String, String> titles = new HashMap<>();
            for (var r : RuleSet.load(rulesFile).rules())
                titles.put(r.id, r.title.replaceAll("\\$\\{[A-Za-z0-9]+\\}", "\u2026"));
            for (FixStore.Fix f : fs.all()) {
                JsonObject x = FixStore.json(f);
                x.addProperty("count", f.count());
                JsonArray labels = new JsonArray();
                for (String k : f.targets()) {
                    if (k.startsWith("rule:")) {
                        String id = k.substring(5);
                        labels.add(titles.getOrDefault(id, id) + " (" + id + (titles.containsKey(id) ? "" : ", rule no longer exists") + ")");
                    } else if (k.startsWith("word:")) labels.add("The text says \"" + k.substring(5) + "\"");
                    else labels.add("Mod " + k.substring(4));
                }
                x.add("labels", labels);
                out.add(x);
            }
        }
        o.add("fixes", out);
        return o;
    }

    /** A cause that was fixed before shows up again: the fix, what it was for, how often and when it last worked. */
    public record Regression(String incidentId, String fixText, String what, int count, long lastUseMs) {
    }

    /**
     * Whether this incident brings back a cause staff already fixed: one of its probable causes, knock-on effects or
     * blamed mods has a fix that was last used more than a day ago (so not the same outbreak) and not on this incident.
     * Null when not.
     */
    public Regression regressionFor(String id, long nowMs) {
        FixStore fs = fixes;
        if (fs == null) return null;
        Map<String, String> labels = new LinkedHashMap<>();
        for (FixTarget t : fixTargets(id))
            if ((t.role().equals("root") || t.role().equals("fallout")) && (t.key().startsWith("rule:") || t.key().startsWith("mod:")))
                labels.put(t.key(), t.label());
        if (labels.isEmpty()) return null;
        for (FixStore.Fix f : fs.forTargets(labels.keySet())) {
            if (f.uses().isEmpty() || f.uses().stream().anyMatch(u -> u.incident().equals(id))) continue;
            if (nowMs - f.last().atMs() < 86_400_000L) continue;
            String what = f.targets().stream().filter(labels::containsKey).map(labels::get).findFirst().orElse("");
            return new Regression(id, f.text(), what, f.count(), f.last().atMs());
        }
        return null;
    }

    /** The first probable cause the analysis found for this incident (its title), or null. */
    public String probableCause(String id) {
        try {
            for (JsonElement e : store.readAnalysis(id))
                if (e instanceof JsonObject a && a.get("report") instanceof JsonObject rep && rep.get("root") instanceof JsonArray root)
                    for (JsonElement f : root)
                        if (f instanceof JsonObject fo && fo.has("title")) return Text.note(fo.get("title").getAsString(), 200);
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    /** A fix players may read: the text, what it is for (in plain words), how often it worked, when it last did. */
    public record KnownIssue(String text, List<String> forWhat, int count, long lastMs) {
    }

    /**
     * Known issues for players (/knownissues): fixes staff marked "tell players" that worked in the last 60 days, most
     * used first. Nothing from the logs, no player names.
     */
    public List<KnownIssue> knownIssues(int max) {
        FixStore fs = fixes;
        if (fs == null) return List.of();
        long from = clock.getAsLong() - 60L * 86_400_000L;
        Map<String, String> titles = new HashMap<>();
        for (var r : RuleSet.load(rulesFile).rules()) titles.put(r.id, r.title.replaceAll("\\$\\{[A-Za-z0-9]+\\}", "\u2026"));
        List<KnownIssue> out = new ArrayList<>();
        for (FixStore.Fix f : fs.all()) {
            if (!f.tellPlayers() || f.last() == null || f.last().atMs() < from) continue;
            List<String> what = new ArrayList<>();
            for (String k : f.targets()) {
                if (what.size() >= 3) break;
                if (k.startsWith("rule:")) what.add(titles.getOrDefault(k.substring(5), k.substring(5)));
                else if (k.startsWith("mod:")) what.add("Mod " + k.substring(4));
                else if (k.startsWith("word:")) what.add("When you see \"" + k.substring(5) + "\"");
            }
            out.add(new KnownIssue(f.text(), what, f.count(), f.last().atMs()));
        }
        out.sort(Comparator.comparingInt(KnownIssue::count).reversed().thenComparing(Comparator.comparingLong(KnownIssue::lastMs).reversed()));
        return out.size() > max ? out.subList(0, max) : out;
    }

    /**
     * The most-used fix for one target ("mod:id" or "rule:id") as {text, count}, or null.
     */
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
        List<String> keep = new ArrayList<>();
        for (String t : keepTargets) {
            if (!t.startsWith("word:")) keep.add(t);
            else {
                String k = FixStore.wordTarget(t.substring(5));
                if (k == null) throw new Refused("\"" + Text.note(t.substring(5), 60) + "\" cannot be used: 2 to 60 letters, digits, spaces or / : _ . - characters.");
                keep.add(k);
            }
        }
        fs.edit(fixId, text, tellPlayers, keep);
    }

    public void removeFix(String fixId) {
        FixStore fs = fixes;
        if (fs == null) throw new Refused("Fixes are not available.");
        fs.remove(fixId);
    }

    private JsonArray knownFixesJson(String id, List<FixTarget> targets) {
        JsonArray out = new JsonArray();
        FixStore fs = fixes;
        if (fs == null) return out;
        Map<String, String> labels = new HashMap<>();
        for (FixTarget t : targets) labels.put(t.key(), t.label());
        for (FixStore.Fix f : fixesFor(fs, id, labels.keySet())) {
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
     * The staff-written fix players may see for this incident (marked "tell players"), or null. Nothing from the logs.
     */
    public String playerFixText(String id) {
        FixStore fs = fixes;
        if (fs == null || !store.exists(id)) return null;
        List<String> keys = fixTargets(id).stream().map(FixTarget::key).toList();
        return fixesFor(fs, id, keys).stream().filter(FixStore.Fix::tellPlayers).map(FixStore.Fix::text).findFirst().orElse(null);
    }

    // ---- Discord tickets
    public JsonArray tickets(String id) {
        return store.tickets(id);
    }

    public boolean linkTicket(String id, String guild, String channel, String name, String by, JsonArray earlier) {
        boolean added = store.linkTicket(id, guild, channel, name, by, clock.getAsLong(), earlier);
        if (added) rebuildReport(id);
        return added;
    }

    public void addTicketMessage(String id, String channel, JsonObject message) {
        store.addTicketMessage(id, channel, message);
    }

    /** The incident's category ("report", "client", "server", ...), or "" when it cannot be read. */
    public String category(String id) {
        try {
            String text = store.readIncident(id);
            if (text == null) return "";
            JsonObject o = JsonParser.parseString(text).getAsJsonObject();
            return o.has("category") ? o.get("category").getAsString() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * A player's game sent the files for their bug report (log, session, pictures).
     */
    public int attachReport(String id, String name, JsonObject body) {
        if (!store.exists(id)) throw new Refused("That report no longer exists.");
        int n = ReportUploads.attach(store, this, id, name, body, clock.getAsLong());
        rebuildReport(id);
        return n;
    }

    private final Map<String, String> reportTexts = new ConcurrentHashMap<>();

    /**
     * What the player wrote in a bug report (never changes, so it is cached; at most 300 characters here).
     */
    public String reportText(String id) {
        String c = reportTexts.get(id);
        if (c != null) return c;
        String t = "";
        try {
            JsonObject o = JsonParser.parseString(store.readIncident(id)).getAsJsonObject();
            if (o.has("reason")) t = o.get("reason").getAsString();
        } catch (RuntimeException ignored) {
        }
        if (t.length() > 300) t = t.substring(0, 299) + "\u2026";
        if (reportTexts.size() > 5000) reportTexts.clear();
        reportTexts.put(id, t);
        return t;
    }

    /**
     * A bug report picture's bytes (name from detail().images), or null.
     */
    public byte[] image(String id, String name) {
        return store.readImage(id, name);
    }

    public void setTicketAnswer(String id, String channel, String messageId) {
        store.setTicketAnswer(id, channel, messageId);
    }

    public void closeTicket(String id, String channel) {
        store.closeTicket(id, channel, clock.getAsLong());
    }

    public void unlinkTicket(String id, String channel) {
        if (!store.unlinkTicket(id, channel)) throw new Refused("That ticket is not linked here.");
        rebuildReport(id);
    }

    /**
     * Every incident with a linked Discord ticket: channel id -> incident ids. Reads every incident's ticket file (at start).
     */
    public Map<String, List<String>> ticketIndex() {
        Map<String, List<String>> out = new HashMap<>();
        for (String id : store.ids()) {
            try {
                for (JsonElement e : store.tickets(id))
                    if (e instanceof JsonObject o && o.has("channel") && !o.has("closedAtMs"))
                        out.computeIfAbsent(o.get("channel").getAsString(), k -> new ArrayList<>()).add(id);
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    /**
     * The newest incident with this incident ID ("CF-XXXXXX"), or null.
     */
    public static String findByCode(String code, List<IncidentView> views) {
        if (code == null) return null;
        IncidentView best = null;
        for (IncidentView v : views)
            if (IncidentCode.of(v.id()).equals(code) && (best == null || v.timeMs() > best.timeMs())) best = v;
        return best == null ? null : best.id();
    }

    /**
     * The chat line for a player who joins after this incident, or null (no fix players may see, or already told).
     * Marks the incident as told. Call off the server thread (reads files).
     */
    public String playerFixMessage(String id) {
        FixStore fs = fixes;
        if (fs == null || !store.exists(id) || fs.wasNotified(id)) return null;
        List<FixTarget> targets = fixTargets(id);
        Map<String, FixTarget> byKey = new LinkedHashMap<>();
        for (FixTarget t : targets) byKey.put(t.key(), t);
        // prefer a fix for a probable cause, then knock-on, then the rest
        FixStore.Fix best = null;
        FixTarget why = null;
        int bestRank = 9;
        for (FixStore.Fix f : fs.forIncident(id))
            if (f.tellPlayers() && f.targets().isEmpty() && best == null) {
                best = f;
                bestRank = 0;
            }
        for (FixStore.Fix f : fs.forTargets(byKey.keySet())) {
            if (!f.tellPlayers()) continue;
            for (String k : f.targets()) {
                FixTarget t = byKey.get(k);
                if (t == null) continue;
                int rank = switch (t.role()) {
                    case "root" -> 0;
                    case "fallout" -> 1;
                    case "diff" -> 2;
                    default -> 3;
                };
                if (rank < bestRank) {
                    best = f;
                    why = t;
                    bestRank = rank;
                }
            }
        }
        if (best == null) return null;
        if (!fs.markNotified(id)) return null;
        String when = "";
        try {
            JsonObject inc = JsonParser.parseString(store.readIncident(id)).getAsJsonObject();
            String t = inc.get("time").getAsString();
            when = " on " + t.substring(0, 10) + " " + t.substring(11, 16) + " UTC";
        } catch (RuntimeException ignored) {
        }
        // Only the staff-written fix goes to the player, never text from the logs.
        String msg = "About your crash " + IncidentCode.of(id) + when + ": what fixed this before"
                + (best.count() > 1 ? " (" + best.count() + " times)" : "") + ": " + best.text();
        return Text.note(msg, 400).replace("\u00a7", "").replace('\n', ' ');
    }

    public ModInventory modInventory() {
        return mods;
    }

    /**
     * A player's companion sent its mod list (POST /api/client-mods).
     */
    public int acceptClientMods(JsonObject body) {
        ModInventory m = mods;
        if (m == null) throw new Refused("mod lists are not collected on this server");
        return m.putClientMods(body, clock.getAsLong());
    }

    public record UploadResult(String incidentId, boolean matched, int files) {
    }

    /**
     * Stores a companion upload (see ClientUploads). Throws Refused with a message that is safe to show the sender.
     */
    public UploadResult acceptClientUpload(JsonObject body) {
        ClientUploads.Result r = new ClientUploads(store, this, clock).accept(body);
        if (r.incidentId() != null) rebuildReport(r.incidentId());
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
            var nv = IncidentView.parse(newId, JsonParser.parseString(text).getAsJsonObject());
            if (nv == null || "client".equals(nv.category())) return;
            List<String> ids = store.ids();
            String best = null;
            long bestTime = Long.MIN_VALUE;   // only the newest matching client upload is absorbed
            for (int i = ids.size() - 1; i >= 0 && i >= ids.size() - 200; i--) {
                String cid = ids.get(i);
                if (cid.equals(newId)) continue;
                String ct = store.readIncident(cid);
                if (ct == null) continue;
                var cv = IncidentView.parse(cid, JsonParser.parseString(ct).getAsJsonObject());
                if (cv == null || !"client".equals(cv.category())) continue;
                boolean same = nv.name().equalsIgnoreCase(cv.name()) || (nv.uuid() != null && cv.uuid() != null && nv.uuid().replace("-", "").equalsIgnoreCase(cv.uuid().replace("-", "")));
                if (!same || Math.abs(nv.timeMs() - cv.timeMs()) > ClientUploads.MATCH_WINDOW_MS) continue;
                if (cv.timeMs() > bestTime) {
                    best = cid;
                    bestTime = cv.timeMs();
                }
            }
            if (best == null) return;
            for (var l : store.logs(best)) {
                String body = store.readLog(best, l.file());
                if (body != null && !body.isBlank()) addLogText(newId, l.name(), body, l.addedBy(), l.source());
            }
            for (var n : store.notes(best)) {
                if (!n.author().isEmpty() && !n.author().startsWith("client"))
                    store.addNote(newId, n.author(), n.text(), n.createdMs());
            }
            store.deleteIncident(best);
            warn.accept("merged client upload " + best + " into incident " + newId);
        } catch (RuntimeException e) {
            warn.accept("could not merge client upload into incident " + newId + ": " + e);
        }
    }

    public String status(String id) {
        return store.status(id);
    }

    public int analysisRank(String id) {
        return store.analysisRank(id);
    }

    public String severityOverride(String id) {
        var s = store.severity(id);
        return s == null ? "" : s.severity();
    }

    public void setSeverity(String id, String severity, String by) {
        store.setSeverity(id, severity, by, clock.getAsLong());
    }

    public IncidentStore.Counts counts(String id) {
        return store.counts(id);
    }

    // ------------------------------------------------------------------ one incident, everything

    /**
     * Everything the incident page shows, as JSON. Throws Refused if the incident is gone or its file is unreadable.
     */
    public JsonObject detail(String id) {
        String text = store.readIncident(id);
        if (text == null) throw new Refused("That incident no longer exists or its file is damaged.");
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("code", IncidentCode.of(id));
        try {
            o.add("discordTickets", store.tickets(id));
        } catch (RuntimeException ignored) {
        }
        try {
            List<String> imgs = store.images(id);
            if (!imgs.isEmpty()) {
                JsonArray a = new JsonArray();
                imgs.forEach(a::add);
                o.add("images", a);
            }
        } catch (RuntimeException ignored) {
        }
        try {
            JsonArray g = new JsonArray();
            genericRules().forEach(g::add);
            o.add("genericRules", g);
        } catch (RuntimeException ignored) {
        }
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
        for (FixTarget t : targets) {
            JsonObject x = new JsonObject();
            x.addProperty("key", t.key());
            x.addProperty("label", t.label());
            x.addProperty("role", t.role());
            tj.add(x);
        }
        o.add("fixTargets", tj);
        o.add("knownFixes", knownFixesJson(id, targets));
        // where to report the mods this incident blames (their declared issue trackers)
        JsonArray trackers = new JsonArray();
        for (FixTarget t : targets) {
            if (!t.key().startsWith("mod:") || t.role().equals("diff") || trackers.size() >= 3) continue;
            String mod = t.key().substring(4), url = issueTrackers.get(mod);
            if (url == null) continue;
            JsonObject x = new JsonObject();
            x.addProperty("mod", mod);
            x.addProperty("url", url);
            trackers.add(x);
        }
        if (!trackers.isEmpty()) o.add("issueTrackers", trackers);
        o.add("similar", similarJson(id));
        o.addProperty("status", store.status(id));
        var sv = store.severity(id);
        if (sv != null) {
            JsonObject so = new JsonObject();
            so.addProperty("severity", sv.severity());
            so.addProperty("by", sv.by());
            so.addProperty("atMs", sv.atMs());
            o.add("severityOverride", so);
        }
        JsonArray hist = new JsonArray();
        for (IncidentStore.StatusChange c : store.statusHistory(id)) {
            JsonObject h = new JsonObject();
            h.addProperty("status", c.status());
            h.addProperty("by", c.by());
            h.addProperty("atMs", c.atMs());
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

    /**
     * Rebuilds report.html. Never throws: a failed rebuild must not undo the change that caused it.
     */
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

    /**
     * Staff delete an incident from the panel: the whole folder goes. Fixes keep their count (the incident link just stops working).
     */
    public void deleteIncident(String id) {
        if (!store.exists(id)) throw new Refused("That incident no longer exists.");
        if (!store.deleteIncident(id))
            throw new Refused("Could not delete the incident (disk problem; see the server log).");
    }

    public int fixUsesSince(long fromMs) {
        FixStore fs = fixes;
        return fs == null ? 0 : fs.usesSince(fromMs);
    }

    public void setStatus(String id, String status, String by) {
        store.setStatus(id, status, by, clock.getAsLong());
    }

    public void saveRule(JsonObject rule) {
        staffRules.save(rule);
    }

    /**
     * Share: this server's rules, switched-off built-in rules, mod rules and fixes (without their history), as one file.
     */
    public JsonObject exportShare() {
        return SharePack.export(staffRules, mods, fixes, clock.getAsLong());
    }

    /**
     * Share: what importing this file would change (apply = false), or import it. One import at a time.
     */
    public synchronized JsonObject importShare(JsonObject pack, boolean apply, boolean replace) {
        return SharePack.importPack(pack, staffRules, mods, fixes, apply, replace, clock.getAsLong());
    }

    public void deleteRule(String id) {
        staffRules.delete(id);
    }

    public void disableRule(String id, boolean disabled) {
        staffRules.setDisabled(id, disabled);
    }

    /**
     * Runs one not-yet-saved rule over a sample text; nothing is stored.
     */
    public JsonObject testRule(JsonObject rule, String sample) {
        String rid = rule.has("id") && rule.get("id").isJsonPrimitive() ? rule.get("id").getAsString() : "";
        JsonObject r = StaffRules.validate(rule, staffRules.base(rid));
        JsonObject root = new JsonObject();
        JsonArray a = new JsonArray();
        a.add(r);
        root.add("rules", a);
        RuleSet rs = RuleSet.fromJson(root.toString(), "rule");
        String text = Text.tail(sample == null ? "" : sample, 200_000);
        acquire();
        try {
            return result("test", new Analyzer(rs).analyze(text, "sample", false));
        } finally {
            slot.release();
        }
    }

    /**
     * Rules the analyzer currently uses (built-in plus the staff file), for the panel's Rules page.
     */
    public JsonObject rulesJson() {
        RuleSet rs = RuleSet.load(rulesFile);
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (var r : rs.rules()) {
            JsonObject x = new JsonObject();
            x.addProperty("id", r.id);
            x.addProperty("severity", r.severity);
            x.addProperty("role", r.role.name().toLowerCase());
            x.addProperty("title", r.title);
            x.addProperty("explanation", r.explanation);
            x.addProperty("action", r.action);
            x.addProperty("match", r.match.pattern());
            x.addProperty("scope", r.scope.name().toLowerCase());
            x.addProperty("ignoreCase", (r.match.flags() & Pattern.CASE_INSENSITIVE) != 0);
            if (r.appliesToLog != r.appliesToCrashReport) {
                JsonArray ap = new JsonArray();
                ap.add(r.appliesToLog ? "log" : "crash-report");
                x.add("applies", ap);
            }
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

    public void addLink(String id, String url, String by) {
        store.addLink(id, url, by, clock.getAsLong());
        rebuildReport(id);
    }

    public void removeLink(String id, String url) {
        if (!store.removeLink(id, url)) throw new Refused("That link was not on the incident.");
        rebuildReport(id);
    }

    /**
     * Stores the player's parsed session report (see SessionInfo) and rebuilds the report.
     */
    public void setSession(String id, JsonObject session) {
        store.writeSession(id, session);
        rebuildReport(id);
    }

    public void addNote(String id, String by, String text) {
        store.addNote(id, by, text, clock.getAsLong());
        rebuildReport(id);
    }

    public void editNote(String id, String noteId, String text, String by) {
        store.editNote(id, noteId, text, by, clock.getAsLong());
        rebuildReport(id);
    }

    public void deleteNote(String id, String noteId) {
        if (!store.deleteNote(id, noteId)) throw new Refused("That note no longer exists.");
        rebuildReport(id);
    }

    // ------------------------------------------------------------------ attached logs

    /**
     * Analyzes first (so a busy analyzer leaves nothing half-done), then stores the log and its result, then rebuilds the report.
     */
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
            try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
                long len = f.length();
                int n = (int) Math.min(len, 256 * 1024L);
                byte[] buf = new byte[n];
                f.seek(len - n);
                f.readFully(buf);
                raw = new String(buf, StandardCharsets.UTF_8);
            }
            String[] all = raw.split("\\r?\\n", -1);
            int end = all.length;
            while (end > 0 && all[end - 1].isEmpty()) end--;
            int start = Math.max(0, end - lines);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                String l = all[i];
                if (i == start && start == 0 && raw.length() >= 256 * 1024) continue; // first line may be cut off
                String c = Redactor.clean(l, 2000);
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
        WatchWords w = watch;
        if (w != null) for (WatchWords.Hit h : w.check(id, info.name(), body, clock.getAsLong())) {
            try {
                watchListener.accept(h);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * Analyzes an attached log again with the current rules (and their staff notes), replacing its old result.
     */
    public void reanalyzeLog(String id, String file) {
        IncidentStore.LogInfo info = store.logs(id).stream().filter(l -> l.file().equals(file)).findFirst()
                .orElseThrow(() -> new Refused("That log is not attached to the incident."));
        String body = store.readLog(id, file);
        if (body == null) throw new Refused("That log's file is missing.");
        putAnalysis(id, info, analyze(body, info.name(), info.truncated()));
        rebuildReport(id);
    }

    /**
     * Adds or replaces the analysis entry of one log (read-modify-write of analysis.json, one at a time).
     */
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

    /**
     * The stored text of an attached log, for download. Refused if that log is not attached to the incident.
     */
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

    /**
     * kind is "latest" (logs/latest.log) or "crash" (the newest file in crash-reports/).
     */
    public JsonObject analyzeServer(String kind) {
        Path file;
        if ("latest".equals(kind)) file = gameDir.resolve("logs").resolve("latest.log");
        else if ("crash".equals(kind)) file = newestCrashReport().orElse(null);
        else throw new Refused("Unknown source.");
        if (file == null || !Files.isRegularFile(file))
            throw new Refused("latest".equals(kind) ? "There is no logs/latest.log on this server." : "There are no crash reports on this server.");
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
                    .max(Comparator.comparingLong(f -> {
                        try {
                            return Files.getLastModifiedTime(f).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }));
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
            if (!slot.tryAcquire(5, TimeUnit.SECONDS))
                throw new Refused("Another analysis is running. Try again in a moment.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted. Try again.");
        }
    }

    private static JsonObject reportJson(Report r) {
        return JsonParser.parseString(r.toJson()).getAsJsonObject();
    }

    // ------------------------------------------------------------------ json for the API

    public static JsonArray linksJson(List<IncidentStore.Link> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.Link l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("url", l.url());
            o.addProperty("addedBy", l.addedBy());
            o.addProperty("atMs", l.atMs());
            a.add(o);
        }
        return a;
    }

    public static JsonArray notesJson(List<IncidentStore.Note> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.Note n : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", n.id());
            o.addProperty("author", n.author());
            o.addProperty("createdMs", n.createdMs());
            o.addProperty("editedMs", n.editedMs());
            o.addProperty("editedBy", n.editedBy());
            o.addProperty("text", n.text());
            a.add(o);
        }
        return a;
    }

    public static JsonArray logsJson(List<IncidentStore.LogInfo> list) {
        JsonArray a = new JsonArray();
        for (IncidentStore.LogInfo l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("file", l.file());
            o.addProperty("name", l.name());
            o.addProperty("addedBy", l.addedBy());
            o.addProperty("atMs", l.atMs());
            o.addProperty("chars", l.chars());
            o.addProperty("truncated", l.truncated());
            o.addProperty("source", IncidentStore.shownSource(l.source()));
            a.add(o);
        }
        return a;
    }
}
