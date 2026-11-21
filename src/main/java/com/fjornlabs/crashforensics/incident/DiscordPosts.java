package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.Redactor;
import com.fjornlabs.crashforensics.core.SeverityRater;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the Discord messages (embeds) from data the mod already has. Every text that came from logs or players is
 * cleaned (IP addresses, home folders), markdown is escaped and mentions are neutralised; the only mention ever allowed
 * is the configured role ping. Discord's size limits are respected. No Minecraft classes, no network.
 */
public final class DiscordPosts {
    private DiscordPosts() {}

    public static int color(String severity, boolean resolved) {
        if (resolved) return 0x3FB950;
        return switch (severity == null ? "" : severity) {
            case "critical" -> 0xE5484D;
            case "high" -> 0xF0883E;
            case "medium" -> 0xD29922;
            default -> 0x58A6FF;
        };
    }

    /** One line of untrusted text, safe for Discord. */
    public static String safe(String s, int max) {
        String t = Redactor.clean(s == null ? "" : s, max);
        t = t.replaceAll("[*_~|>`\\\\\\[\\]]", "\\\\$0");
        return t.replace("@", "@​").replace("#", "#​");
    }

    private static String cap(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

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
     * @param detail IncidentService.detail(id); @param rating its automatic severity; @param severity the one used (manual override wins)
     * @param link panel link or null; @param ping role id to mention, or null
     */
    public static JsonObject incident(JsonObject detail, SeverityRater.Rating rating, String severity, String link, String ping) {
        JsonObject inc = detail.getAsJsonObject("incident");
        String cat = str(inc, "category");
        String player = inc.get("player") instanceof JsonObject p ? str(p, "name") : "";
        String status = str(detail, "status");
        boolean resolved = status.equals("resolved") || status.equals("false_positive");
        String title = switch (cat) {
            case "server" -> str(inc, "phase").equals("unclean") ? "Server stopped without a clean shutdown" : "Server crash";
            case "client" -> "Client crash: " + safe(player, 32);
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
        else if (rating != null) for (String r : rating.reasons().subList(0, Math.min(3, rating.reasons().size()))) sev.append("\n").append(safe(r, 120));
        field(fields, "Severity", sev.toString(), false);

        Set<String> causes = new LinkedHashSet<>();
        if (detail.get("analysis") instanceof JsonArray an) for (JsonElement a : an) {
            if (a instanceof JsonObject x && x.get("report") instanceof JsonObject rep && rep.get("root") instanceof JsonArray root)
                for (JsonElement f : root) if (f instanceof JsonObject fo && fo.has("title") && causes.size() < 3) causes.add("• " + safe(fo.get("title").getAsString(), 150));
        }
        int logs = detail.get("logs") instanceof JsonArray l ? l.size() : 0;
        field(fields, "Likely cause", causes.isEmpty() ? (logs == 0 ? "No logs attached yet." : "No known cause in the " + logs + " attached log(s).") : String.join("\n", causes), false);

        if (detail.get("knownFixes") instanceof JsonArray kf && !kf.isEmpty() && kf.get(0) instanceof JsonObject fx) {
            int n = fx.has("count") ? fx.get("count").getAsInt() : 1;
            field(fields, "Known fix" + (n > 1 ? " (worked " + n + "×)" : ""), safe(str(fx, "text"), 300), false);
        }

        if (cat.equals("server")) {
            if (inc.get("playersOnline") instanceof JsonArray po) {
                StringBuilder b = new StringBuilder();
                for (JsonElement x : po) { if (b.length() > 0) b.append(", "); if (b.length() > 600) { b.append("…"); break; } b.append(safe(x.getAsString(), 32)); }
                field(fields, "Players online", b.length() == 0 ? "nobody" : b.toString(), true);
            }
            if (inc.has("serverUptimeMs")) field(fields, "Up for", IncidentReport.duration(inc.get("serverUptimeMs").getAsLong()), true);
        }
        if (inc.get("server") instanceof JsonObject srv && srv.has("msptAvg")) {
            double mspt = srv.get("msptAvg").getAsDouble();
            field(fields, "Server tick", String.format(Locale.ROOT, "%.1f ms%s", mspt, mspt > 50 ? " (lagging)" : ""), true);
        }
        if (!status.isEmpty() && !status.equals("new")) {
            String by = "";
            if (detail.get("statusHistory") instanceof JsonArray h && !h.isEmpty() && h.get(h.size() - 1) instanceof JsonObject last) by = " by " + safe(str(last, "by"), 32);
            field(fields, "Status", statusName(status) + by, true);
        }
        e.add("fields", fields);
        JsonObject footer = new JsonObject();
        footer.addProperty("text", cap(str(detail, "id"), 120));
        e.add("footer", footer);
        String t = str(inc, "time");
        if (!t.isEmpty()) e.addProperty("timestamp", t);
        return message(e, link, "Open in panel", ping);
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
            for (JsonElement x : be) { if (b.length() > 400) break; JsonObject r = x.getAsJsonObject(); b.append(b.length() == 0 ? "" : ", ").append(safe(str(r, "type"), 60)).append(" ×").append(num(r, "count")); }
            field(fields, "Block entities here", b.toString(), false);
        }
        if (num(p, "crashReports") > 0 && p.get("crashReportTypes") instanceof JsonArray ty) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : ty) { JsonObject r = x.getAsJsonObject(); b.append(b.length() == 0 ? "" : ", ").append(safe(str(r, "type"), 60)).append(" (").append(safe(str(r, "kind"), 20)).append(")"); }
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
            for (JsonElement x : rs) { if (b.length() > 600) break; b.append(b.length() == 0 ? "" : "\n").append("• ").append(safe(str(x.getAsJsonObject(), "title"), 120)); }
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

    /** Counts for the digest, filled by DiscordService. */
    public record Digest(String period, int incidents, Map<String, Integer> byKind, int serverCrashes, int open, int resolved,
                         List<String> topPlayers, List<String> topAlerts, int fixesUsed, String healthLine) {}

    public static JsonObject digest(Digest d, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", "Crash Forensics " + d.period() + " summary");
        e.addProperty("color", d.serverCrashes() > 0 ? 0xF0883E : 0x58A6FF);
        JsonArray fields = new JsonArray();
        StringBuilder kinds = new StringBuilder();
        d.byKind().forEach((k, n) -> kinds.append(kinds.length() == 0 ? "" : "\n").append(IncidentReport.kindTitle(k)).append(": ").append(n));
        field(fields, "Incidents", d.incidents() + (kinds.length() == 0 ? "" : "\n" + kinds), true);
        field(fields, "Server crashes", String.valueOf(d.serverCrashes()), true);
        field(fields, "Status", d.open() + " still open, " + d.resolved() + " resolved", true);
        if (!d.topPlayers().isEmpty()) field(fields, "Most affected players", String.join("\n", d.topPlayers().stream().map(s -> safe(s, 60)).toList()), true);
        if (!d.topAlerts().isEmpty()) field(fields, "Active alerts", String.join("\n", d.topAlerts().stream().map(s -> safe(s, 100)).toList()), true);
        field(fields, "Fixes used", d.fixesUsed() + " time(s)", true);
        if (d.healthLine() != null) field(fields, "Server health", safe(d.healthLine(), 200), false);
        e.add("fields", fields);
        e.addProperty("timestamp", Instant.now().toString());
        return message(e, link, "Open the panel", null);
    }

    public static JsonObject test(String what, String link) {
        JsonObject e = new JsonObject();
        e.addProperty("title", "Crash Forensics test message");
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
        if (ping != null && com.fjornlabs.crashforensics.core.DiscordBot.SNOWFLAKE.matcher(ping).matches()) {
            o.addProperty("content", "<@&" + ping + ">");
            JsonArray roles = new JsonArray(); roles.add(ping); am.add("roles", roles);
        } else o.addProperty("content", "");
        o.add("allowed_mentions", am);
        if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
            JsonObject btn = new JsonObject();
            btn.addProperty("type", 2); btn.addProperty("style", 5); btn.addProperty("label", linkLabel); btn.addProperty("url", cap(link, 512));
            JsonArray row = new JsonArray(); row.add(btn);
            JsonObject ar = new JsonObject(); ar.addProperty("type", 1); ar.add("components", row);
            JsonArray comps = new JsonArray(); comps.add(ar);
            o.add("components", comps);
        }
        return o;
    }

    private static String statusName(String s) {
        return switch (s) { case "investigating" -> "Investigating"; case "resolved" -> "Resolved"; case "false_positive" -> "False positive"; default -> s; };
    }

    private static String names(JsonElement arr) {
        if (!(arr instanceof JsonArray a) || a.isEmpty()) return "";
        StringBuilder b = new StringBuilder(": ");
        int n = 0;
        for (JsonElement x : a) { if (n++ >= 8) break; if (n > 1) b.append(", "); b.append(safe(x.getAsString(), 32)); }
        return b.toString();
    }

    private static String str(JsonObject o, String k) { return o != null && o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : ""; }
    private static int num(JsonObject o, String k) { try { return o != null && o.has(k) ? o.get(k).getAsInt() : 0; } catch (RuntimeException e) { return 0; } }
}
