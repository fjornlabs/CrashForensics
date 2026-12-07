package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A bug report for a mod's issue tracker, made from one incident: suggested title, environment, what happened, likely
 * cause, the crash report and error lines, and the mod list. Issues are public, so on top of the normal redaction (IP
 * addresses, home folders) player names, UUIDs and the server address are replaced. No panel links.
 * A player's bug report gets its own layout: what the player wrote, not a crash or disconnect. Notes staff wrote on the
 * incident are included in every kind, as context for the mod author (notes the mod added itself are left out).
 */
public final class BugReport {
    private static final int MAX_MD = 60_000, MAX_CRASH_IN_MD = 35_000, MAX_ERROR_LINES = 80, MAX_ZIP_BYTES = 20_000_000;
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern MC = Pattern.compile("Minecraft Version: (\\S+)"), NEO = Pattern.compile("NeoForge: (\\S+)"),
            JAVA = Pattern.compile("Java Version: ([^\\r\\n]+)"), OS = Pattern.compile("Operating System: ([^\\r\\n]+)");

    /**
     * What the report is made from; IncidentService fills it. logs: name -> text (already redacted when stored).
     */
    public record Input(String id, JsonObject detail, Map<String, String> logs, Map<String, String> mods,
                        String modsSource) {
    }

    private BugReport() {
    }

    /**
     * Replaces player names, UUIDs and the server address.
     */
    static String scrub(String text, Set<String> names, Set<String> addresses) {
        String t = UUID.matcher(text).replaceAll("<uuid>");
        for (String a : addresses) if (a.length() >= 4) t = t.replace(a, "<server>");
        for (String n : names)
            if (n.length() >= 3)
                t = t.replaceAll("(?i)(?<![A-Za-z0-9])" + Pattern.quote(n) + "(?![A-Za-z0-9])", "<player>");   // also inside ids like ..._name_1
        return t;
    }

    private static Set<String> names(JsonObject detail) {
        Set<String> out = new LinkedHashSet<>();
        JsonObject inc = detail.getAsJsonObject("incident");
        if (inc.get("player") instanceof JsonObject p && p.has("name")) out.add(p.get("name").getAsString());
        if (inc.get("playersOnline") instanceof JsonArray a) for (JsonElement e : a) out.add(e.getAsString());
        if (detail.get("session") instanceof JsonObject s && s.has("from")) out.add(s.get("from").getAsString());
        if (detail.get("logs") instanceof JsonArray logs) for (JsonElement e : logs) {
            String by = e.getAsJsonObject().has("addedBy") ? e.getAsJsonObject().get("addedBy").getAsString() : "";
            Matcher m = Pattern.compile("^client \\((.+)\\)$").matcher(by);
            if (m.find()) out.add(m.group(1));
        }
        out.removeIf(String::isBlank);
        return out;
    }

    private static Set<String> addresses(JsonObject detail) {
        Set<String> out = new LinkedHashSet<>();
        if (detail.get("session") instanceof JsonObject s && s.get("rows") instanceof JsonArray rows)
            for (JsonElement r : rows)
                if ("Server it was on".equals(r.getAsJsonObject().get("label").getAsString()))
                    out.add(r.getAsJsonObject().get("text").getAsString());
        return out;
    }

    public static String markdown(Input in) {
        JsonObject d = in.detail(), inc = d.getAsJsonObject("incident");
        Set<String> names = names(d), addrs = addresses(d);
        String crash = null;
        for (var e : in.logs().entrySet())
            if (e.getKey().contains("crash-report")) {
                crash = e.getValue();
                break;
            }

        // the mod the analysis points at, and what Minecraft says happened
        String mod = null, modVersion = null, what = null, exception = null;
        List<String> causes = new ArrayList<>();
        if (d.get("analysis") instanceof JsonArray an) for (JsonElement a : an) {
            if (!(a instanceof JsonObject x) || !(x.get("report") instanceof JsonObject rep)) continue;
            if (rep.get("root") instanceof JsonArray root) for (JsonElement f : root) {
                JsonObject fo = f.getAsJsonObject();
                String title = fo.has("title") ? fo.get("title").getAsString() : "";
                if (!title.isEmpty() && causes.size() < 5 && !causes.contains(title)) causes.add(title);
                if (mod == null && fo.get("values") instanceof JsonObject v && v.has("mod")) {
                    mod = v.get("mod").getAsString();
                    if (v.has("version")) modVersion = v.get("version").getAsString();
                }
            }
            if (rep.get("info") instanceof JsonArray info) for (JsonElement f : info) {
                JsonObject fo = f.getAsJsonObject();
                if (fo.has("rule") && fo.get("rule").getAsString().equals("crash.summary") && fo.get("values") instanceof JsonObject v) {
                    if (what == null && v.has("what")) what = v.get("what").getAsString();
                    if (exception == null && v.has("exception")) exception = v.get("exception").getAsString();
                }
            }
        }
        if (mod != null && modVersion == null) modVersion = in.mods().get(mod);

        String mc = find(MC, crash), neo = find(NEO, crash), java = find(JAVA, crash), os = find(OS, crash);
        if (d.get("session") instanceof JsonObject s && s.get("rows") instanceof JsonArray rows)
            for (JsonElement r : rows) {
                String l = r.getAsJsonObject().get("label").getAsString(), t = r.getAsJsonObject().get("text").getAsString();
                if (l.equals("Java") && java == null) java = t;
                if (l.equals("Operating system") && os == null) os = t;
                if (l.equals("Game version") && mc == null) {
                    Matcher m = Pattern.compile("Minecraft (\\S+)(?:, NeoForge (\\S+))?").matcher(t);
                    if (m.find()) {
                        mc = m.group(1);
                        if (neo == null) neo = m.group(2);
                    }
                }
            }
        if (mc == null) mc = in.mods().get("minecraft");
        if (neo == null) neo = in.mods().get("neoforge");

        String reason = inc.has("reason") ? inc.get("reason").getAsString() : "";
        String cat0 = inc.has("category") ? inc.get("category").getAsString() : "";
        if (cat0.equals("report")) {
            String md = scrub(reportMarkdown(in, inc, reason, mc, neo, java, os), names, addrs);
            return md.length() > MAX_MD ? md.substring(0, MAX_MD - 200) + "\n```\n\n_(cut to fit GitHub's size limit; attach the files from the zip)_\n" : md;
        }
        String headline = what != null ? what : exception != null ? exception : reason;
        StringBuilder b = new StringBuilder(8192);
        b.append("<!-- Suggested title: [").append(mc == null ? "?" : mc).append("] ").append(oneLine(headline, 120))
                .append(mod != null ? " (" + mod + (modVersion != null ? " " + modVersion : "") + ")" : "").append(" -->\n\n");
        b.append("## What happened\n\n");
        String cat = inc.has("category") ? inc.get("category").getAsString() : "";
        b.append(switch (cat) {
            case "server" -> "The dedicated server crashed.";
            case "client" -> "A player's game crashed.";
            default -> "A player's game crashed or lost the connection while playing on a dedicated server.";
        }).append(' ').append(oneLine(reason, 300)).append("\n\n");
        if (exception != null)
            b.append("Exception: `").append(oneLine(exception, 300).replace("`", "'")).append("`\n\n");

        b.append("## Environment\n\n");
        row(b, "Minecraft", mc);
        row(b, "NeoForge", neo);
        if (mod != null) row(b, mod, modVersion);
        row(b, "Java", java);
        row(b, "OS", os);
        row(b, "Side", cat.equals("server") ? "dedicated server" : "client (multiplayer)");
        b.append('\n');

        if (!causes.isEmpty()) {
            b.append("## What the crash report points at\n\n");
            for (String c : causes) b.append("- ").append(oneLine(c, 200)).append('\n');
            b.append("\n_Found by automatic analysis (CrashForensics); please double-check._\n\n");
        }

        staffNotes(b, d);
        if (crash != null) {
            b.append("## Crash report\n\n<details><summary>crash report</summary>\n\n```\n").append(cut(crash, MAX_CRASH_IN_MD)).append("\n```\n\n</details>\n\n");
        }
        List<String> errors = errorLines(in.logs());
        if (!errors.isEmpty()) {
            b.append("## Errors from the log\n\n<details><summary>").append(errors.size()).append(" lines</summary>\n\n```\n");
            for (String l : errors) b.append(l).append('\n');
            b.append("```\n\n</details>\n\n");
        }
        if (!in.mods().isEmpty()) {
            b.append("## Mod list (").append(in.mods().size()).append(", ").append(in.modsSource()).append(")\n\n<details><summary>mods</summary>\n\n```\n");
            in.mods().forEach((k, v) -> b.append(k).append(v == null || v.isEmpty() ? "" : " " + v).append('\n'));
            b.append("```\n\n</details>\n\n");
        }
        b.append("---\n_Generated by CrashForensics. Player names, UUIDs, IP addresses, server address and home folders were removed._\n");
        String md = scrub(b.toString(), names, addrs);
        return md.length() > MAX_MD ? md.substring(0, MAX_MD - 200) + "\n```\n\n_(cut to fit GitHub's size limit; attach the files from the zip)_\n" : md;
    }

    /**
     * A player's bug report: what they wrote, staff notes, where it happened, the environment, errors from the files they
     * sent and the mod list. No crash wording: nothing crashed.
     */
    private static String reportMarkdown(Input in, JsonObject inc, String text, String mc, String neo, String java, String os) {
        JsonObject d = in.detail();
        StringBuilder b = new StringBuilder(8192);
        b.append("<!-- Suggested title: [").append(mc == null ? "?" : mc).append("] ").append(oneLine(text, 120)).append(" -->\n\n");
        b.append("## What the player reported\n\n");
        for (String l : text.strip().split("\\r?\\n")) b.append("> ").append(l).append('\n');
        b.append('\n');
        if (inc.get("reportedAt") instanceof JsonObject at && at.has("dim"))
            b.append("Reported while in `").append(oneLine(at.get("dim").getAsString(), 80).replace("`", "'")).append("`.\n\n");
        staffNotes(b, d);
        b.append("## Environment\n\n");
        row(b, "Minecraft", mc);
        row(b, "NeoForge", neo);
        row(b, "Java", java);
        row(b, "OS", os);
        row(b, "Side", "client (multiplayer, dedicated server)");
        b.append('\n');
        List<String> errors = errorLines(in.logs());
        if (!errors.isEmpty()) {
            b.append("## Errors from the attached logs\n\n<details><summary>").append(errors.size()).append(" lines</summary>\n\n```\n");
            for (String l : errors) b.append(l).append('\n');
            b.append("```\n\n</details>\n\n");
        }
        int pics = d.get("images") instanceof JsonArray im ? im.size() : 0;
        if (pics > 0) b.append("_The player added ").append(pics).append(pics == 1 ? " screenshot" : " screenshots").append("; attach ").append(pics == 1 ? "it" : "them").append(" from the server panel if ").append(pics == 1 ? "it helps" : "they help").append("._\n\n");
        if (!in.mods().isEmpty()) {
            b.append("## Mod list (").append(in.mods().size()).append(", ").append(in.modsSource()).append(")\n\n<details><summary>mods</summary>\n\n```\n");
            in.mods().forEach((k, v) -> b.append(k).append(v == null || v.isEmpty() ? "" : " " + v).append('\n'));
            b.append("```\n\n</details>\n\n");
        }
        b.append("---\n_Generated by CrashForensics. Player names, UUIDs, IP addresses, server address and home folders were removed._\n");
        return b.toString();
    }

    /** Authors of notes the mod writes itself; everything else was written by staff. */
    private static final Set<String> AUTO_AUTHORS = Set.of("discord", "spark", "crashforensics", "system", "");

    /**
     * "Notes from the server staff": the notes people wrote on the incident, oldest first, without their names.
     */
    private static void staffNotes(StringBuilder b, JsonObject d) {
        if (!(d.get("notes") instanceof JsonArray notes)) return;
        List<String> out = new ArrayList<>();
        for (JsonElement e : notes) {
            if (!(e instanceof JsonObject n) || !n.has("text")) continue;
            String author = n.has("author") && n.get("author").isJsonPrimitive() ? n.get("author").getAsString() : "";
            if (AUTO_AUTHORS.contains(author.strip().toLowerCase(Locale.ROOT))) continue;
            String t = n.get("text").getAsString().strip();
            if (!t.isEmpty() && out.size() < 20) out.add(cut(t, 2000));
        }
        if (out.isEmpty()) return;
        b.append("## Notes from the server staff\n\n");
        for (String t : out) {
            String[] lines = t.split("\\r?\\n");
            b.append("- ").append(lines[0]).append('\n');
            for (int i = 1; i < lines.length; i++) b.append("  ").append(lines[i]).append('\n');
        }
        b.append('\n');
    }

    /**
     * issue.md plus every attached log (scrubbed the same way) in logs/.
     */
    public static byte[] zip(Input in) throws IOException {
        Set<String> names = names(in.detail()), addrs = addresses(in.detail());
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            put(z, "issue.md", markdown(in));
            for (var e : in.logs().entrySet()) {
                if (bos.size() > MAX_ZIP_BYTES) break;
                put(z, "logs/" + Text.label(e.getKey(), "log.txt"), scrub(e.getValue(), names, addrs));
            }
            if (!in.mods().isEmpty()) {
                StringBuilder b = new StringBuilder();
                in.mods().forEach((k, v) -> b.append(k).append(v == null || v.isEmpty() ? "" : " " + v).append('\n'));
                put(z, "mods.txt", b.toString());
            }
        }
        return bos.toByteArray();
    }

    private static void put(ZipOutputStream z, String name, String text) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    /**
     * ERROR/FATAL lines from the non-crash-report logs, each with the stack lines right after it.
     */
    private static List<String> errorLines(Map<String, String> logs) {
        List<String> out = new ArrayList<>();
        for (var e : logs.entrySet()) {
            if (e.getKey().contains("crash-report") || e.getKey().contains("session")) continue;
            String[] lines = e.getValue().split("\\r?\\n");
            for (int i = 0; i < lines.length && out.size() < MAX_ERROR_LINES; i++) {
                if (!lines[i].contains("/ERROR]") && !lines[i].contains("/FATAL]")) continue;
                out.add(cut(lines[i], 400));
                for (int j = i + 1; j < lines.length && j <= i + 10 && out.size() < MAX_ERROR_LINES; j++) {
                    String l = lines[j];
                    if (!(l.startsWith("\tat ") || l.startsWith("Caused by") || l.matches("^\\s+at .*") || l.matches("^[a-zA-Z_$][\\w.$]*(Exception|Error)\\b.*")))
                        break;
                    out.add(cut(l, 300));
                    i = j;
                }
            }
        }
        return out;
    }

    private static void row(StringBuilder b, String k, String v) {
        if (v != null && !v.isBlank()) b.append("- **").append(k).append(":** ").append(oneLine(v, 160)).append('\n');
    }

    private static String find(Pattern p, String text) {
        if (text == null) return null;
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).strip() : null;
    }

    private static String oneLine(String s, int max) {
        return cut(s.replace('\n', ' ').replace('\r', ' ').strip(), max);
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
