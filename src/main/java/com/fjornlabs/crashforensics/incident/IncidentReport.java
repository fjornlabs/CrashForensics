package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * The standalone report.html kept in each incident folder. Self-contained, no scripts, every value HTML-escaped.
 * It is rebuilt whenever something about the incident changes (a log, a note, a ticket link, the session), so it always shows the
 * newest picture. The panel shows the same facts from the same data.
 */
public final class IncidentReport {
    private static final int MAX_FINDINGS_PER_LOG = 40;

    private IncidentReport() {
    }

    public static String kindTitle(String category) {
        return switch (category == null ? "" : category) {
            case "abrupt" -> "Connection broke";
            case "timeout" -> "Timed out";
            case "exception" -> "Network error";
            case "other" -> "Other disconnect";
            case "client" -> "Client crash report";
            case "server" -> "Server crash";
            case "lag" -> "Server lag";
            case "health" -> "Server health";
            case "report" -> "Bug report";
            default -> category == null || category.isEmpty() ? "Unknown" : category;
        };
    }

    public static String kindExplanation(String category) {
        return switch (category == null ? "" : category) {
            case "report" ->
                    "A player reported a problem with /bugreport (not a crash). What they wrote, where they stood and what was around them were recorded; their game may have added its log, pictures they chose and its mod list.";
            case "health" ->
                    "Something about the server was clearly out of the ordinary: TPS or memory compared with what is normal for this server, entities piling up, many players dropping at once, disk space, or a slow start.";
            case "lag" ->
                    "The tick time stayed high for several seconds. What was around the players and how many entities each dimension had were recorded at that moment.";
            case "server" ->
                    "The server itself crashed or stopped without a clean shutdown. Everyone online was disconnected. It was recorded when the server started again.";
            case "abrupt" ->
                    "The server logged a normal-looking disconnect, but a connection error came just before it. The game most likely crashed, was killed, or lost its network.";
            case "timeout" ->
                    "The server stopped hearing from the player. This can be a client crash, a network drop, or the server stalling.";
            case "exception" -> "The connection failed with an internal error.";
            case "other" -> "A disconnect reason that is not on the ignore list.";
            default -> "";
        };
    }

    public static String duration(long ms) {
        long s = Math.round(Math.max(0, ms) / 1000.0);
        if (s < 90) return s + " seconds";
        long m = Math.round(s / 60.0);
        if (m < 120) return m + " minutes";
        return (Math.round(m / 6.0) / 10.0) + " hours";
    }

    public static String build(String id, JsonObject inc, JsonArray analysis, JsonObject session, List<IncidentStore.Link> links, List<IncidentStore.Note> notes,
                               List<IncidentStore.LogInfo> logs, List<String> context, long nowMs) {
        StringBuilder b = new StringBuilder(16_384);
        JsonObject player = obj(inc, "player"), server = obj(inc, "server"), last = obj(inc, "lastKnown");
        String cat0 = str(inc, "category", "");
        String noun = "report".equals(cat0) ? "bug report" : "incident", Noun = "report".equals(cat0) ? "Bug report" : "Incident";
        String name = "server".equals(cat0) ? "server crash" : "lag".equals(cat0) ? "server lag" : "health".equals(cat0) ? "server health" : str(player, "name", "unknown player");
        b.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>").append(Noun).append(": ").append(esc(name)).append("</title><style>")
                .append(":root{--bg:#fff;--fg:#1b1f24;--mut:#59636e;--line:#d0d7de;--card:#f6f8fa;--warn:#9a6700;--bad:#cf222e}")
                .append("@media(prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--mut:#8b949e;--line:#30363d;--card:#161b22;--warn:#d29922;--bad:#ff7b72}}")
                .append("body{background:var(--bg);color:var(--fg);font:15px/1.5 system-ui,sans-serif;margin:0;padding:16px;max-width:960px;margin-inline:auto}")
                .append("h1{font-size:22px;margin-bottom:4px}h2{font-size:17px;margin-top:26px;border-bottom:1px solid var(--line);padding-bottom:4px}h3{font-size:15px;margin:14px 0 4px}")
                .append("table{border-collapse:collapse;width:100%;font-size:14px}th,td{text-align:left;padding:5px 8px;border-bottom:1px solid var(--line);vertical-align:top}")
                .append("th{color:var(--mut);font-weight:600}.card{background:var(--card);border:1px solid var(--line);border-radius:6px;padding:8px 12px;margin:8px 0}")
                .append(".mut{color:var(--mut)}.warn{color:var(--warn)}.bad{color:var(--bad)}dl{display:grid;grid-template-columns:max-content 1fr;gap:3px 16px}dt{color:var(--mut)}dd{margin:0}")
                .append(".note{white-space:pre-wrap;word-break:break-word}</style></head><body>");
        b.append("<h1>").append("report".equals(cat0) ? "Bug report from " : "Incident: ").append(esc(name)).append("</h1><p class=\"mut\">").append(esc(id)).append(" &middot; report built ")
                .append(esc(Instant.ofEpochMilli(nowMs).toString())).append(" UTC. IP addresses are never stored.</p>");

        String cat = str(inc, "category", "");
        b.append("<p><b>").append(esc(kindTitle(cat))).append("</b>");
        if (!kindExplanation(cat).isEmpty()) b.append(" &ndash; ").append(esc(kindExplanation(cat)));
        b.append("</p><dl>");
        row(b, "When", str(inc, "time", ""));
        boolean noPlayer = cat.equals("server") || cat.equals("lag") || cat.equals("health");
        row(b, noPlayer || cat.equals("client") ? "What happened" : "Reason the server logged", str(inc, "reason", ""));
        String phase = str(inc, "phase", "");
        row(b, "Stage", switch (phase) {
            case "play" -> "In the game";
            case "login", "configuration" -> "While joining (" + phase + ")";
            case "running" -> "While the server was running";
            case "loading" -> "While the server was starting (mods loading)";
            case "unclean" -> "Stopped without a clean shutdown";
            case "tps" -> "TPS drop";
            case "memory-spike" -> "Memory spike";
            case "memory-full" -> "Memory nearly full";
            case "memory-climb" -> "Memory keeps climbing";
            case "entities" -> "Entity build-up";
            case "mass-disconnect" -> "Mass disconnect";
            case "disk-low" -> "Disk space low";
            case "disk-filling" -> "Disk filling up";
            case "world-growth" -> "World folder growing fast";
            case "slow-start" -> "Slow server start";
            case "cpu-high" -> "Server using all the CPU";
            case "gc-pressure" -> "Memory clean-up (GC) pauses";
            case "tick-spikes" -> "Server stuttering";
            default -> "";
        });
        if (inc.has("sessionMs") && inc.get("sessionMs").isJsonPrimitive())
            row(b, "Time in the game before it ended", duration(inc.get("sessionMs").getAsLong()));
        if (server != null && server.has("msptAvg")) {
            double mspt = server.get("msptAvg").getAsDouble();
            row(b, "Server speed", String.format(Locale.ROOT, "%.1f ms per tick (%s), %d %splayer(s) online", mspt, mspt > 50 ? "lagging" : "healthy", num(server, "playersOnline"), noPlayer ? "" : "other "));
        }
        b.append("</dl>");

        b.append("<h2>What the attached logs show</h2>");
        if (analysis == null || analysis.isEmpty()) {
            b.append("<p class=\"mut\">No log attached yet. Attach a client crash report or log to this " + noun + " in the panel and it will be analyzed here.</p>");
        } else {
            for (JsonElement e : analysis) {
                if (!e.isJsonObject()) continue;
                JsonObject a = e.getAsJsonObject();
                JsonObject rep = obj(a, "report");
                b.append("<h3>Log: ").append(esc(str(a, "name", "log"))).append("</h3>");
                if (rep == null) {
                    b.append("<p class=\"mut\">No result.</p>");
                    continue;
                }
                findings(b, rep);
            }
        }

        JsonArray sysNotes = arr(inc, "notes");
        if (sysNotes != null && !sysNotes.isEmpty()) {
            b.append("<h2>About this ").append(noun).append("</h2><ul>");
            for (JsonElement e : sysNotes)
                if (e.isJsonPrimitive()) b.append("<li>").append(esc(e.getAsString())).append("</li>");
            b.append("</ul>");
        }

        if (!noPlayer) {
            b.append("<h2>Alerts for this place</h2>");
            if (context == null || context.isEmpty())
                b.append("<p class=\"mut\">None of the places this player was at is in an alert.</p>");
            else {
                b.append("<ul>");
                for (String c : context) b.append("<li>").append(esc(c)).append("</li>");
                b.append("</ul>");
            }
        }

        if (session != null) {
            JsonObject sv = SessionInfo.view(session);
            b.append("<h2>Game session</h2><p class=\"mut\">Sent by ").append(esc(str(sv, "from", "the player"))).append("'s game. The server cannot check these details.</p>");
            for (JsonElement w : sv.getAsJsonArray("warnings"))
                b.append("<p class=\"warn\">").append(esc(w.getAsString())).append("</p>");
            b.append("<dl>");
            for (JsonElement r : sv.getAsJsonArray("rows"))
                row(b, str(r.getAsJsonObject(), "label", ""), str(r.getAsJsonObject(), "text", ""));
            b.append("</dl>");
            if (sv.get("jvmArgs") instanceof JsonArray a && !a.isEmpty()) {
                b.append("<details><summary class=\"mut\">Java arguments (").append(a.size()).append(")</summary><pre class=\"note\">");
                for (JsonElement x : a) b.append(esc(x.getAsString())).append('\n');
                b.append("</pre></details>");
            }
        }

        if (last != null) {
            b.append("<h2>Last place the server saw them</h2><p>").append(esc(SuspectContext.dimName(str(last, "dim", "")))).append(", around X ").append(esc(str(last, "x", "?")))
                    .append(", Y ").append(esc(str(last, "y", "?"))).append(", Z ").append(esc(str(last, "z", "?"))).append(" (chunk ").append(num(last, "chunkX")).append(", ")
                    .append(num(last, "chunkZ")).append("), ").append(esc(duration(lng(last, "ageMs")))).append(" before the end.</p>");
        }

        JsonObject be = obj(inc, "blockEntities");
        if (be != null) {
            b.append("<h2>What was around there (block entities)</h2>");
            if (be.has("error"))
                b.append("<p class=\"mut\">Could not count: ").append(esc(str(be, "error", ""))).append("</p>");
            else {
                b.append("<p class=\"mut\">Looked at ").append(num(be, "chunksSampled")).append(" chunks in the ").append(esc(SuspectContext.dimName(str(be, "dimension", "")))).append(" (")
                        .append(num(be, "chunksLoaded")).append(" were loaded).</p>");
                JsonArray types = arr(be, "types");
                if (types != null && !types.isEmpty()) {
                    b.append("<table><tr><th>Type</th><th>How many</th></tr>");
                    int n = 0;
                    for (JsonElement t : types) {
                        if (n++ >= 25 || !t.isJsonObject()) break;
                        b.append("<tr><td>").append(esc(str(t.getAsJsonObject(), "type", "?"))).append("</td><td>").append(num(t.getAsJsonObject(), "count")).append("</td></tr>");
                    }
                    b.append("</table>");
                }
            }
        }

        JsonObject trail = obj(inc, "trail");
        JsonArray chunks = trail == null ? null : arr(trail, "chunksSent");
        if (chunks != null && !chunks.isEmpty()) {
            b.append("<h2>Last chunks sent to them</h2><p class=\"mut\">Newest first. A lead, not proof.</p><table><tr><th>When</th><th>Where</th><th>Chunk</th></tr>");
            for (int i = chunks.size() - 1, n = 0; i >= 0 && n < 15; i--, n++) {
                if (!chunks.get(i).isJsonObject()) continue;
                JsonObject c = chunks.get(i).getAsJsonObject();
                b.append("<tr><td>").append(esc(duration(lng(c, "agoMs")))).append(" before</td><td>").append(esc(SuspectContext.dimName(str(c, "dim", "")))).append("</td><td>")
                        .append(num(c, "cx")).append(", ").append(num(c, "cz")).append("</td></tr>");
            }
            b.append("</table>");
        }

        if (!noPlayer) {
            JsonArray errs = arr(inc, "nearbyNetworkErrors");
            b.append("<h2>Connection errors logged just before</h2>");
            if (errs == null || errs.isEmpty()) b.append("<p class=\"mut\">None.</p>");
            else {
                b.append("<table><tr><th>When</th><th>Log line</th></tr>");
                for (JsonElement e : errs) {
                    if (!e.isJsonObject()) continue;
                    JsonObject j = e.getAsJsonObject();
                    b.append("<tr><td>").append(esc(duration(lng(j, "agoMs")))).append(" before</td><td>").append(esc(str(j, "text", ""))).append("</td></tr>");
                }
                b.append("</table><p class=\"mut\">The log does not say whose connection these belong to.</p>");
            }
        }

        b.append("<h2>Staff notes</h2>");
        if (notes == null || notes.isEmpty()) b.append("<p class=\"mut\">No notes yet.</p>");
        else for (IncidentStore.Note n : notes) {
            b.append("<div class=\"card\"><div class=\"mut\">").append(esc(n.author())).append(", ").append(esc(Instant.ofEpochMilli(n.createdMs()).toString()));
            if (n.editedMs() > 0)
                b.append(" (edited by ").append(esc(n.editedBy())).append(", ").append(esc(Instant.ofEpochMilli(n.editedMs()).toString())).append(")");
            b.append("</div><div class=\"note\">").append(esc(n.text())).append("</div></div>");
        }

        b.append("<h2>Ticket transcripts</h2>");
        if (links == null || links.isEmpty()) b.append("<p class=\"mut\">None linked.</p>");
        else {
            b.append("<ul>");
            for (IncidentStore.Link l : links)
                b.append("<li>").append(esc(l.url())).append(" <span class=\"mut\">added by ").append(esc(l.addedBy())).append(", ").append(esc(Instant.ofEpochMilli(l.atMs()).toString())).append("</span></li>");
            b.append("</ul>");
        }

        b.append("<h2>Attached logs</h2>");
        if (logs == null || logs.isEmpty()) b.append("<p class=\"mut\">None.</p>");
        else {
            b.append("<ul>");
            for (IncidentStore.LogInfo l : logs)
                b.append("<li>").append(esc(l.name())).append(" <span class=\"mut\">(").append(esc(l.source().isEmpty() ? "added" : IncidentStore.shownSource(l.source()))).append(" by ").append(esc(l.addedBy()))
                        .append(", ").append(l.chars()).append(" characters").append(l.truncated() ? ", only the end was kept" : "").append(") &middot; stored as logs/").append(esc(l.file())).append("</span></li>");
            b.append("</ul>");
        }
        return b.append("</body></html>").toString();
    }

    private static void findings(StringBuilder b, JsonObject rep) {
        int shown = 0;
        boolean any = false;
        for (String[] sec : new String[][]{{"root", "Probable cause"}, {"fallout", "Knock-on effects (results of an earlier error, usually not the real problem)"}, {"info", "Also noticed"}}) {
            JsonArray list = arr(rep, sec[0]);
            if (list == null || list.isEmpty()) continue;
            any = true;
            b.append("<p><b>").append(esc(sec[1])).append("</b></p>");
            for (JsonElement e : list) {
                if (!e.isJsonObject() || shown++ >= MAX_FINDINGS_PER_LOG) continue;
                JsonObject f = e.getAsJsonObject();
                b.append("<div class=\"card\"><b>").append(esc(str(f, "title", ""))).append("</b> <span class=\"mut\">[").append(esc(str(f, "severity", ""))).append("] ")
                        .append(esc(str(f, "rule", ""))).append(", seen ").append(num(f, "count")).append("x, first at line ").append(num(f, "firstLine")).append("</span>");
                if (!str(f, "explanation", "").isEmpty()) b.append("<br>").append(esc(str(f, "explanation", "")));
                if (!str(f, "action", "").isEmpty()) b.append("<br><b>Do this:</b> ").append(esc(str(f, "action", "")));
                if (!str(f, "notes", "").isEmpty())
                    b.append("<br><b>Staff notes:</b> ").append(esc(str(f, "notes", "")));
                JsonObject vals = obj(f, "values");
                if (vals != null && !vals.entrySet().isEmpty()) {
                    b.append("<br><span class=\"mut\">Details:");
                    for (var en : vals.entrySet())
                        b.append(' ').append(esc(en.getKey())).append('=').append(esc(en.getValue().isJsonPrimitive() ? en.getValue().getAsString() : ""));
                    b.append("</span>");
                }
                b.append("</div>");
            }
        }
        if (!any) {
            boolean crash = "crash-report".equals(str(rep, "type", ""));
            b.append("<p class=\"mut\">").append(crash ? "No known pattern matched this crash report. That does not mean nothing is wrong; keep the file so a rule can be added." : "No known problems found.").append("</p>");
        }
        JsonArray problems = arr(rep, "problems");
        if (problems != null && !problems.isEmpty()) {
            b.append("<p class=\"warn\">Analyzer notes:</p><ul>");
            for (JsonElement p : problems)
                if (p.isJsonPrimitive()) b.append("<li>").append(esc(p.getAsString())).append("</li>");
            b.append("</ul>");
        }
    }

    private static void row(StringBuilder b, String k, String v) {
        if (v == null || v.isEmpty()) return;
        b.append("<dt>").append(esc(k)).append("</dt><dd>").append(esc(v)).append("</dd>");
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private static JsonObject obj(JsonObject o, String k) {
        return o != null && o.get(k) instanceof JsonObject j ? j : null;
    }

    private static JsonArray arr(JsonObject o, String k) {
        return o != null && o.get(k) instanceof JsonArray j ? j : null;
    }

    private static String str(JsonObject o, String k, String d) {
        return o != null && o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : d;
    }

    private static long lng(JsonObject o, String k) {
        try {
            return o != null && o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static long num(JsonObject o, String k) {
        return lng(o, k);
    }
}
