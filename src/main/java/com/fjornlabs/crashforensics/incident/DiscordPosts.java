package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.*;

/**
 * Builds the Discord messages (embeds) from data the mod already has. Every text that came from logs or players is
 * cleaned (IP addresses, home folders), markdown is escaped and mentions are neutralised; the only mention ever allowed
 * is the configured role ping. Discord's size limits are respected. 
 */
public final class DiscordPosts {
    private DiscordPosts() {
    }

    public static int color(String severity, boolean resolved) {
        if (resolved) return 0x3FB950;
        return switch (severity == null ? "" : severity) {
            case "critical" -> 0xE5484D;
            case "high" -> 0xF0883E;
            case "medium" -> 0xD29922;
            default -> 0x58A6FF;
        };
    }

    /**
     * One line of untrusted text, safe for Discord.
     */
    public static String safe(String s, int max) {
        String t = Redactor.clean(s == null ? "" : s, max);
        t = t.replaceAll("[*_~|>`\\\\\\[\\]]", "\\\\$0");
        return t.replace("@", "@​").replace("#", "#​");
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static void field(JsonArray fields, String name, String value, boolean inline) {
        if (value == null || value.isBlank() || fields.size() >= 20) return;
        JsonObject f = new JsonObject();
        f.addProperty("name", cap(name, 256));
        f.addProperty("value", cap(value, 1024));
        f.addProperty("inline", inline);
        fields.add(f);
    }

    /**
     * The message for one incident.
     *
     * @param detail IncidentService.detail(id); @param rating its automatic severity; @param severity the one used (manual override wins)
     * @param link   panel link or null; @param ping role id to mention, or null
     */
    /** A player's bug report is not an incident: "Report ID" for it, "Incident ID" for the rest. */
    static boolean isReport(JsonObject detail) {
        return detail.get("incident") instanceof JsonObject i && "report".equals(str(i, "category"));
    }

    static String idLabel(JsonObject detail) {
        return isReport(detail) ? "Report ID" : "Incident ID";
    }

    public static JsonObject incident(JsonObject detail, SeverityRater.Rating rating, String severity, String link, String ping) {
        JsonObject inc = detail.getAsJsonObject("incident");
        String cat = str(inc, "category");
        String player = inc.get("player") instanceof JsonObject p ? str(p, "name") : "";
        String status = str(detail, "status");
        boolean resolved = status.equals("resolved") || status.equals("false_positive");
        String title = switch (cat) {
            case "server" ->
                    str(inc, "phase").equals("unclean") ? "Server stopped without a clean shutdown" : "Server crash";
            case "client" -> "Client crash: " + safe(player, 32);
            case "report" -> "Bug report from " + safe(player, 32);
            default -> safe(player, 32) + ": " + IncidentReport.kindTitle(cat);
        };
        JsonObject e = new JsonObject();
        e.addProperty("title", cap((resolved ? "[resolved] " : "") + title, 256));
        if (link != null) e.addProperty("url", link);
        e.addProperty("color", color(severity, resolved));
        e.addProperty("description", cap(safe(str(inc, "reason"), 600), 4096));
        JsonArray fields = new JsonArray();

        StringBuilder sev = new StringBuilder(cap(severity, 20).toUpperCase(Locale.ROOT));
        if (detail.has("severityOverride")) sev.append(" (set by staff)");
        else if (rating != null) for (String r : rating.reasons().subList(0, Math.min(3, rating.reasons().size())))
            sev.append("\n").append(safe(r, 120));
        field(fields, "Severity", sev.toString(), false);

        Set<String> causes = new LinkedHashSet<>();
        if (detail.get("analysis") instanceof JsonArray an) for (JsonElement a : an) {
            if (a instanceof JsonObject x && x.get("report") instanceof JsonObject rep && rep.get("root") instanceof JsonArray root)
                for (JsonElement f : root)
                    if (f instanceof JsonObject fo && fo.has("title") && causes.size() < 3)
                        causes.add("• " + safe(fo.get("title").getAsString(), 150));
        }
        int logs = detail.get("logs") instanceof JsonArray l ? l.size() : 0;
        if (cat.equals("report")) {
            // nothing crashed: only say something when the files the player sent show a cause
            if (!causes.isEmpty()) field(fields, "The attached logs point at", String.join("\n", causes), false);
        } else if (causes.isEmpty()) {
            // no probable cause: say what else the analysis found (knock-on effects, then other findings; never the generic summary rules)
            Set<String> generic = new HashSet<>();
            if (detail.get("genericRules") instanceof JsonArray g) for (JsonElement x : g) generic.add(x.getAsString());
            Set<String> other = new LinkedHashSet<>();
            for (String part : new String[]{"fallout", "info"})
                if (detail.get("analysis") instanceof JsonArray an) for (JsonElement a : an) {
                    if (a instanceof JsonObject x && x.get("report") instanceof JsonObject rep && rep.get(part) instanceof JsonArray list)
                        for (JsonElement f : list)
                            if (f instanceof JsonObject fo && fo.has("title") && !generic.contains(str(fo, "rule")) && other.size() < 3)
                                other.add("• " + safe(fo.get("title").getAsString(), 150));
                }
            field(fields, "Likely cause", logs == 0 ? "No logs attached yet." : other.isEmpty() ? "No known cause in the " + logs + " attached log(s)." : "No probable cause, but the logs show:\n" + String.join("\n", other), false);
        } else field(fields, "Likely cause", String.join("\n", causes), false);

        // what the player(s) did just before: one player's own list, or every player's on a server crash
        if (inc.get("trail") instanceof JsonObject tr && tr.get("actions") instanceof JsonArray acts && !acts.isEmpty())
            field(fields, cat.equals("report") ? "Before reporting" : "Before it happened", actionLines(acts, 8), false);
        if (inc.get("playerActions") instanceof JsonObject pa) {
            int shown = 0;
            for (var pe : pa.entrySet()) {
                if (!(pe.getValue() instanceof JsonArray acts) || acts.isEmpty() || shown++ >= 3) continue;
                field(fields, "What " + safe(pe.getKey(), 32) + " did before", actionLines(acts, 5), false);
            }
        }
        if (detail.get("knownFixes") instanceof JsonArray kf && !kf.isEmpty() && kf.get(0) instanceof JsonObject fx) {
            int n = fx.has("count") ? fx.get("count").getAsInt() : 1;
            field(fields, "Known fix" + (n > 1 ? " (worked " + n + "×)" : ""), safe(str(fx, "text"), 300), false);
        }

        if (cat.equals("server")) {
            if (inc.get("playersOnline") instanceof JsonArray po) {
                StringBuilder b = new StringBuilder();
                for (JsonElement x : po) {
                    if (b.length() > 0) b.append(", ");
                    if (b.length() > 600) {
                        b.append("…");
                        break;
                    }
                    b.append(safe(x.getAsString(), 32));
                }
                field(fields, "Players online", b.length() == 0 ? "nobody" : b.toString(), true);
            }
            if (inc.has("serverUptimeMs"))
                field(fields, "Up for", IncidentReport.duration(inc.get("serverUptimeMs").getAsLong()), true);
        }
        if (inc.get("server") instanceof JsonObject srv && srv.has("msptAvg")) {
            double mspt = srv.get("msptAvg").getAsDouble();
            field(fields, "Server tick", String.format(Locale.ROOT, "%.1f ms%s", mspt, mspt > 50 ? " (lagging)" : ""), true);
        }
        if (!status.isEmpty() && !status.equals("new")) {
            String by = "";
            if (detail.get("statusHistory") instanceof JsonArray h && !h.isEmpty() && h.get(h.size() - 1) instanceof JsonObject last)
                by = " by " + safe(str(last, "by"), 32);
            field(fields, "Status", statusName(status) + by, true);
        }
        e.add("fields", fields);
        JsonObject footer = new JsonObject();
        footer.addProperty("text", idLabel(detail) + " " + IncidentCode.of(str(detail, "id")));
        e.add("footer", footer);
        String t = str(inc, "time");
        if (!t.isEmpty()) e.addProperty("timestamp", t);
        return message(e, link, "Open in panel", ping);
    }

    /**
     * The newest actions, newest first: "12 s before: placed create:mechanical_drill at 4, 5, 6 (x3)". Fits a field.
     */
    private static String actionLines(JsonArray acts, int max) {
        List<String> lines = new ArrayList<>();
        for (int i = acts.size() - 1; i >= 0 && lines.size() < max; i--) {
            if (!(acts.get(i) instanceof JsonObject a) || !a.has("text")) continue;
            long ago = a.has("agoMs") ? a.get("agoMs").getAsLong() : 0;
            int count = a.has("count") ? a.get("count").getAsInt() : 1;
            lines.add(IncidentReport.duration(ago).replace(" seconds", " s").replace(" minutes", " min") + " before: "
                    + safe(a.get("text").getAsString(), 110) + (count > 1 ? " (x" + count + ")" : ""));
        }
        if (acts.size() > lines.size()) lines.add("+" + (acts.size() - lines.size()) + " earlier (panel)");
        return cap(String.join("\n", lines), 1000);
    }

    // ---------------------------------------------------------------- listening bot: tickets, buttons, commands

    /**
     * What anyone may see about an incident (in a ticket or /incident for players): no log text, no other players.
     */
    public static JsonObject forPlayers(JsonObject detail, String fixText, String title) {
        JsonObject inc = detail.getAsJsonObject("incident");
        String status = str(detail, "status");
        JsonObject e = new JsonObject();
        e.addProperty("title", cap(title, 256));
        e.addProperty("color", status.equals("resolved") ? 0x3FB950 : 0x58A6FF);
        JsonArray fields = new JsonArray();
        field(fields, idLabel(detail), str(detail, "code"), true);
        String t = str(inc, "time");
        field(fields, "When", t.length() >= 16 ? t.substring(0, 10) + " " + t.substring(11, 16) + " UTC" : "unknown", true);
        field(fields, "What happened", IncidentReport.kindTitle(str(inc, "category")), true);
        field(fields, "Status", status.isEmpty() || status.equals("new") ? "Not looked at yet" : statusName(status), true);
        field(fields, "Known fix", fixText == null ? "None recorded yet. Staff will look into it." : safe(fixText, 300), false);
        e.add("fields", fields);
        if (!t.isEmpty()) e.addProperty("timestamp", t);
        return message(e, null, "", null);
    }

    /**
     * The bot's answer in a ticket: what anyone may see (no log text), plus a panel link and buttons that only staff can use
     * (status, resolve, "fix worked", and "Staff details", which shows the full view to the staff member who pressed it).
     */
    public static JsonObject ticketAnswer(JsonObject detail, String fixText, String link, boolean buttons) {
        String code = str(detail, "code"), id = str(detail, "id");
        JsonObject msg = forPlayers(detail, fixText, (isReport(detail) ? "Bug report " : "Incident ") + code);
        JsonObject e = msg.getAsJsonArray("embeds").get(0).getAsJsonObject();
        JsonObject inc = detail.getAsJsonObject("incident");
        String player = inc.get("player") instanceof JsonObject p ? str(p, "name") : "";
        JsonArray fields = e.getAsJsonArray("fields");
        JsonArray extra = new JsonArray();
        if (!player.isEmpty()) field(extra, "Player", safe(player, 32), true);
        int logs = detail.get("logs") instanceof JsonArray l ? l.size() : 0;
        field(extra, "Logs attached", logs == 0 ? "none yet (post latest.log or a crash report here)" : String.valueOf(logs), true);
        int tickets = detail.get("discordTickets") instanceof JsonArray t ? t.size() : 0;
        if (tickets > 1) field(extra, "Tickets linked", String.valueOf(tickets), true);
        JsonArray all = new JsonArray();
        for (int i = 0; i < fields.size(); i++) {
            all.add(fields.get(i));
            if (i == 1) for (JsonElement x : extra) all.add(x);
        }
        e.add("fields", all);
        JsonObject footer = new JsonObject();
        footer.addProperty("text", "This conversation is kept with the " + (isReport(detail) ? "bug report" : "incident") + " for staff. Buttons below are for staff only.");
        e.add("footer", footer);
        JsonArray row = new JsonArray();
        row.add(button(1, "Staff details", "cf:details:" + id));
        if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
            JsonObject b = new JsonObject();
            b.addProperty("type", 2);
            b.addProperty("style", 5);
            b.addProperty("label", "Open in panel");
            b.addProperty("url", cap(link, 512));
            row.add(b);
        }
        addRow(msg, row);
        if (buttons) addStaffButtons(msg, detail, true);
        return msg;
    }

    /**
     * "This ticket may be about ..." with a button staff press to link it.
     */
    public static JsonObject suggestion(String code, String player, String when, String why, String incidentId) {
        JsonObject e = new JsonObject();
        e.addProperty("title", "This ticket may be about a recorded crash");
        e.addProperty("color", 0xD29922);
        e.addProperty("description", cap(safe(why, 200) + "\n" + safe(player, 32) + ", " + safe(when, 40) + ", incident ID **" + code + "**.\nIf it is, staff can link the ticket so the conversation is kept with the incident.", 1000));
        JsonObject msg = message(e, null, "", null);
        JsonArray row = new JsonArray();
        row.add(button(1, "Link this ticket", "cf:link:" + incidentId));
        row.add(button(2, "Not related", "cf:nolink:" + incidentId));
        addRow(msg, row);
        return msg;
    }

    /**
     * Staff buttons on an incident post: status changes and "this fix worked".
     */
    public static void addStaffButtons(JsonObject msg, JsonObject detail) {
        addStaffButtons(msg, detail, false);
    }

    /**
     * inTicket: a player opened a ticket about it, so "False positive" is not offered there.
     */
    public static void addStaffButtons(JsonObject msg, JsonObject detail, boolean inTicket) {
        String id = str(detail, "id"), status = str(detail, "status");
        JsonArray row = new JsonArray();
        if (!status.equals("investigating")) row.add(button(2, "Investigating", "cf:st:investigating:" + id));
        if (!status.equals("resolved")) row.add(button(3, "Resolved…", "cf:resolve:" + id));
        if (!inTicket && !status.equals("false_positive"))
            row.add(button(2, "False positive", "cf:st:false_positive:" + id));
        if (!status.equals("new")) row.add(button(2, "Reopen", "cf:st:new:" + id));
        if (detail.get("knownFixes") instanceof JsonArray kf && !kf.isEmpty() && kf.get(0) instanceof JsonObject fx && fx.has("id") && !status.equals("resolved"))
            row.add(button(3, cap("Fix worked: " + safe(str(fx, "text"), 60), 80), "cf:fixok:" + str(fx, "id") + ":" + id));
        if (!row.isEmpty()) addRow(msg, row);
        // a player's incident or bug report: staff can ask the player's game for its log (a second row: one holds 5 buttons)
        JsonObject inc = detail.get("incident") instanceof JsonObject i ? i : new JsonObject();
        String cat = str(inc, "category");
        if (!cat.equals("server") && !cat.equals("lag") && !cat.equals("health") && inc.get("player") instanceof JsonObject p && !str(p, "name").isEmpty()) {
            JsonArray r2 = new JsonArray();
            r2.add(button(2, "Ask for their log", "cf:asklog:" + id));
            addRow(msg, r2);
        }
    }

    public static JsonObject button(int style, String label, String customId) {
        JsonObject b = new JsonObject();
        b.addProperty("type", 2);
        b.addProperty("style", style);
        b.addProperty("label", cap(label, 80));
        b.addProperty("custom_id", cap(customId, 100));
        return b;
    }

    public static void addRow(JsonObject msg, JsonArray buttons) {
        JsonArray comps = msg.get("components") instanceof JsonArray c ? c : new JsonArray();
        if (comps.size() >= 5) return;
        JsonObject ar = new JsonObject();
        ar.addProperty("type", 1);
        ar.add("components", buttons);
        comps.add(ar);
        msg.add("components", comps);
    }

    /**
     * The message with the "report a problem" button (posted by staff from the panel).
     */
    public static JsonObject reportButton(String title, String text, String label) {
        JsonObject e = new JsonObject();
        e.addProperty("title", cap(title, 256));
        if (text != null && !text.isEmpty()) e.addProperty("description", cap(text, 4000));
        e.addProperty("color", 0x58A6FF);
        JsonObject m = new JsonObject();
        JsonArray embeds = new JsonArray();
        embeds.add(e);
        m.add("embeds", embeds);
        JsonObject am = new JsonObject();
        am.add("parse", new JsonArray());
        m.add("allowed_mentions", am);
        JsonArray row = new JsonArray();
        row.add(button(1, label, "cf:bugform:open"));
        addRow(m, row);
        return m;
    }

    /**
     * A plain embed message (for command answers).
     */
    public static JsonObject simple(String title, String text, int color) {
        JsonObject e = new JsonObject();
        e.addProperty("title", cap(title, 256));
        if (text != null && !text.isEmpty()) e.addProperty("description", cap(text, 4000));
        e.addProperty("color", color);
        return message(e, null, "", null);
    }

    public static JsonObject chunkAlert(JsonObject p, String link) {
        String dim = str(p, "dim");
        JsonObject e = new JsonObject();
        e.addProperty("title", cap("Suspect area: " + safe(SuspectContext.dimName(dim), 60) + " chunk " + num(p, "cx") + ", " + num(p, "cz"), 256));
        e.addProperty("color", color(str(p, "sev"), false));
        e.addProperty("description", "Several players had their last moments here. This is a lead, not proof: check the area as staff.");
        JsonArray fields = new JsonArray();
        field(fields, "Blocks", "around " + num(p, "blockX") + ", " + num(p, "blockZ"), true);
        field(fields, "Players", num(p, "players") + names(p.get("playerNames")), true);
        if (p.get("blockEntitiesHere") instanceof JsonArray be && !be.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : be) {
                if (b.length() > 400) break;
                JsonObject r = x.getAsJsonObject();
                b.append(b.length() == 0 ? "" : ", ").append(safe(str(r, "type"), 60)).append(" ×").append(num(r, "count"));
            }
            field(fields, "Block entities here", b.toString(), false);
        }
        if (num(p, "crashReports") > 0 && p.get("crashReportTypes") instanceof JsonArray ty) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : ty) {
                JsonObject r = x.getAsJsonObject();
                b.append(b.length() == 0 ? "" : ", ").append(safe(str(r, "type"), 60)).append(" (").append(safe(str(r, "kind"), 20)).append(")");
            }
            field(fields, "Crash reports point here", num(p, "crashReports") + " report(s): " + b + " at " + num(p, "crashBlockX") + " " + num(p, "crashBlockY") + " " + num(p, "crashBlockZ"), false);
        }
        e.add("fields", fields);
        return message(e, link, "Open alerts", null);
    }

    public static JsonObject modAlert(JsonObject m, String link) {
        boolean blamed = "blamed".equals(str(m, "kind"));
        JsonObject e = new JsonObject();
        e.addProperty("title", cap("Mod alert: " + safe(str(m, "mod"), 64), 256));
        e.addProperty("color", color(str(m, "sev"), false));
        e.addProperty("description", blamed ? "Named as the cause in " + num(m, "count") + " different incidents."
                : num(m, "count") + " affected players are missing it or have a different version than the server.");
        JsonArray fields = new JsonArray();
        field(fields, "Players", names(m.get("playerNames")).replaceFirst("^: ", ""), true);
        if (blamed && m.get("reasons") instanceof JsonArray rs && !rs.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : rs) {
                if (b.length() > 600) break;
                b.append(b.length() == 0 ? "" : "\n").append("• ").append(safe(str(x.getAsJsonObject(), "title"), 120));
            }
            field(fields, "Findings", b.toString(), false);
        }
        if (!blamed && m.get("versions") instanceof JsonArray vs && !vs.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : vs) b.append(b.length() == 0 ? "" : "\n").append(safe(x.getAsString(), 100));
            field(fields, "Versions", b.toString(), false);
        }
        if (m.get("knownFix") instanceof JsonObject fx) field(fields, "Known fix", safe(str(fx, "text"), 300), false);
        e.add("fields", fields);
        return message(e, link, "Open alerts", null);
    }

    private static String dimensionName(String d) {
        return switch (d) {
            case "memory" -> "Max memory";
            case "gpu" -> "Graphics card";
            case "os" -> "Operating system";
            case "java" -> "Java";
            default -> d;
        };
    }

    public static JsonObject systemAlert(JsonObject s, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", cap("Players' systems: " + dimensionName(str(s, "dimension")) + " " + safe(str(s, "group"), 60) + " crashes more", 256));
        e.addProperty("color", color(str(s, "sev"), false));
        e.addProperty("description", num(s, "players") + " players with this crash " + s.get("perPlayer").getAsDouble() + " times each in " + num(s, "days")
                + " days, against " + s.get("average").getAsDouble() + " on average. A lead, not proof: worth telling those players what helps (e.g. more memory, a driver update).");
        return message(e, link, "Open alerts", null);
    }

    public static JsonObject spike(JsonObject s, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", "Crash spike: " + num(s, "lastHour") + " incidents in the last hour");
        e.addProperty("color", 0xE5484D);
        double normal = s.get("normalPerHour").getAsDouble();
        e.addProperty("description", "Normally about " + normal + " per hour" + (s.get("factor").getAsDouble() > 0 ? " (" + s.get("factor").getAsDouble() + "\u00d7 more)" : "")
                + ". " + num(s, "players") + " player(s) affected" + (num(s, "serverCrashes") > 0 ? ", " + num(s, "serverCrashes") + " server crash(es)" : "")
                + ". Something changed: an update, a broken chunk or the host?");
        return message(e, link, "Open the panel", null);
    }

    public static JsonObject watchHit(WatchWords.Hit h, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", cap("Watch word found: " + safe(h.word(), 60), 256));
        if (link != null) e.addProperty("url", link);
        e.addProperty("color", 0xD29922);
        e.addProperty("description", cap("In " + safe(h.log(), 80) + ", line " + h.line() + ":\n" + safe(h.text(), 300), 4096));
        JsonObject footer = new JsonObject();
        footer.addProperty("text", cap(h.incident(), 120));
        e.add("footer", footer);
        return message(e, link, "Open in panel", null);
    }

    /**
     * New problems from the server log watch (one message, at most 5).
     */
    public static JsonObject logProblems(List<LogWatch.Post> ps, String link) {
        JsonObject e = new JsonObject();
        boolean bad = ps.stream().anyMatch(p -> p.severity().equals("critical") || p.level().equals("FATAL"));
        e.addProperty("title", ps.size() == 1 ? cap("Server log: " + safe(ps.get(0).ruleTitle().isEmpty() ? ps.get(0).level() + " from " + ps.get(0).logger() : ps.get(0).ruleTitle(), 200), 256)
                : ps.size() + " new problems in the server log");
        e.addProperty("color", bad ? 0xF85149 : 0xD29922);
        StringBuilder b = new StringBuilder("Seen while the server runs (not a crash yet).\n");
        for (var p : ps.subList(0, Math.min(5, ps.size()))) {
            b.append("\n**").append(safe(p.ruleTitle().isEmpty() ? p.level() + " from " + p.logger() : p.ruleTitle(), 150)).append("**");
            b.append(p.lastHour() > 1 ? " (" + p.lastHour() + " times in the last hour)" : "").append("\n");
            b.append("`").append(safe(p.message(), 220).replace("`", "'")).append("`\n");
            if (!p.action().isEmpty()) b.append("What to do: ").append(safe(p.action(), 250)).append("\n");
        }
        e.addProperty("description", cap(b.toString(), 4000));
        return message(e, link, "Open in panel", null);
    }

    /**
     * Counts for the digest, filled by DiscordService.
     */
    public static JsonObject digest(JsonObject d, String link) {
        int days = d.get("days").getAsInt();
        JsonObject e = new JsonObject();
        e.addProperty("title", "CrashForensics " + (days == 7 ? "weekly" : days == 1 ? "daily" : days + "-day") + " summary");
        int server = d.get("serverCrashes").getAsInt();
        e.addProperty("color", server > 0 ? 0xF0883E : 0x58A6FF);
        JsonArray fields = new JsonArray();
        int n = d.get("incidents").getAsInt(), prev = d.get("previousIncidents").getAsInt();
        StringBuilder inc = new StringBuilder().append(n).append(n == prev ? " (same as the " + (days == 1 ? "day" : "week") + " before)" : n > prev ? " (\u2191 " + (n - prev) + " from " + prev + ")" : " (\u2193 " + (prev - n) + " from " + prev + ")");
        for (var k : d.getAsJsonObject("byKind").entrySet())
            inc.append("\n").append(IncidentReport.kindTitle(k.getKey())).append(": ").append(k.getValue().getAsInt());
        field(fields, "Incidents", inc.toString(), true);
        field(fields, "Server crashes", server + (d.get("previousServerCrashes").getAsInt() != server ? " (before: " + d.get("previousServerCrashes").getAsInt() + ")" : ""), true);
        field(fields, "Status", d.get("openFromPeriod").getAsInt() + " of these still open, " + d.get("resolvedFromPeriod").getAsInt() + " resolved\n" + d.get("openNow").getAsInt() + " open in total", true);
        field(fields, "Top causes", lines(d.getAsJsonArray("topCauses"), "title"), false);
        field(fields, "Mods blamed", lines(d.getAsJsonArray("topMods"), "mod"), true);
        field(fields, "Most affected players", lines(d.getAsJsonArray("topPlayers"), "name"), true);
        StringBuilder h = new StringBuilder();
        for (JsonElement x : d.getAsJsonArray("health")) {
            if (h.length() > 0) h.append("\n");
            h.append(x.getAsJsonObject().get("title").getAsString());
        }
        field(fields, "Health events", h.toString(), true);
        StringBuilder ch = new StringBuilder();
        for (JsonElement x : d.getAsJsonArray("modChanges")) {
            if (ch.length() > 0) ch.append("\n");
            ch.append(x.getAsJsonObject().get("count").getAsInt()).append(" mod change(s): ").append(joinArr(x.getAsJsonObject().getAsJsonArray("changes"), 4));
        }
        for (JsonElement x : d.getAsJsonArray("configChanges")) {
            if (ch.length() > 0) ch.append("\n");
            ch.append(x.getAsJsonObject().get("count").getAsInt()).append(" config file(s): ").append(joinArr(x.getAsJsonObject().getAsJsonArray("files"), 4));
        }
        field(fields, "Changes", ch.toString(), false);
        field(fields, "Active alerts", joinArr(d.getAsJsonArray("alerts"), 8).replace(", ", "\n"), true);
        field(fields, "Fixes used", d.get("fixesUsed").getAsInt() + " time(s)", true);
        if (d.has("healthLine"))
            field(fields, "Server health now", safe(d.get("healthLine").getAsString(), 200), false);
        e.add("fields", fields);
        e.addProperty("timestamp", Instant.now().toString());
        return message(e, link, "Open the panel", null);
    }

    private static String lines(JsonArray a, String key) {
        StringBuilder b = new StringBuilder();
        for (JsonElement x : a) {
            JsonObject o = x.getAsJsonObject();
            if (b.length() > 0) b.append("\n");
            b.append(safe(o.get(key).getAsString(), 90)).append(" (").append(o.get("count").getAsInt()).append(")");
        }
        return b.toString();
    }

    private static String joinArr(JsonArray a, int max) {
        StringBuilder b = new StringBuilder();
        int i = 0;
        for (JsonElement x : a) {
            if (i++ >= max) {
                b.append(", +").append(a.size() - max).append(" more");
                break;
            }
            if (b.length() > 0) b.append(", ");
            b.append(safe(x.getAsString(), 80));
        }
        return b.toString();
    }

    public static JsonObject test(String what, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", "CrashForensics test message");
        e.addProperty("color", 0x3FB950);
        e.addProperty("description", "If you can read this, " + what + " work here.");
        return message(e, link, "Open the panel", null);
    }

    private static JsonObject message(JsonObject embed, String link, String linkLabel, String ping) {
        JsonObject o = new JsonObject();
        JsonArray embeds = new JsonArray();
        embeds.add(embed);
        o.add("embeds", embeds);
        JsonObject am = new JsonObject();
        am.add("parse", new JsonArray());
        if (ping != null && DiscordBot.SNOWFLAKE.matcher(ping).matches()) {
            o.addProperty("content", "<@&" + ping + ">");
            JsonArray roles = new JsonArray();
            roles.add(ping);
            am.add("roles", roles);
        } else o.addProperty("content", "");
        o.add("allowed_mentions", am);
        if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
            JsonObject btn = new JsonObject();
            btn.addProperty("type", 2);
            btn.addProperty("style", 5);
            btn.addProperty("label", linkLabel);
            btn.addProperty("url", cap(link, 512));
            JsonArray row = new JsonArray();
            row.add(btn);
            JsonObject ar = new JsonObject();
            ar.addProperty("type", 1);
            ar.add("components", row);
            JsonArray comps = new JsonArray();
            comps.add(ar);
            o.add("components", comps);
        }
        return o;
    }

    private static String statusName(String s) {
        return switch (s) {
            case "investigating" -> "Investigating";
            case "resolved" -> "Resolved";
            case "false_positive" -> "False positive";
            default -> s;
        };
    }

    private static String names(JsonElement arr) {
        if (!(arr instanceof JsonArray a) || a.isEmpty()) return "";
        StringBuilder b = new StringBuilder(": ");
        int n = 0;
        for (JsonElement x : a) {
            if (n++ >= 8) break;
            if (n > 1) b.append(", ");
            b.append(safe(x.getAsString(), 32));
        }
        return b.toString();
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static int num(JsonObject o, String k) {
        try {
            return o != null && o.has(k) ? o.get(k).getAsInt() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
