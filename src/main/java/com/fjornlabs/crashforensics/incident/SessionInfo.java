package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Turns the client companion's session report (client/SessionReport, plain "Key: value" text) into a small structured
 * object for the incident's "Game session" section. The text comes from a player's game, so it is UNTRUSTED: only known
 * keys are read, every value is cut to size and cleaned, and the mod list is ignored (the mod-list upload covers mods).
 */
public final class SessionInfo {
    public static final String FILE_NAME = "session-report.txt";
    private static final int MAX_ARGS = 40;

    private SessionInfo() {
    }

    /**
     * @return the parsed session, or null if the text is not a session report.
     */
    public static JsonObject parse(String text) {
        if (text == null || !(text.startsWith("---- CrashForensics session report ----") || text.startsWith("---- Crash Forensics session report ----")))
            return null;   // the second: clients before the rename
        JsonObject o = new JsonObject();
        JsonArray args = new JsonArray();
        boolean inArgs = false;
        for (String raw : text.split("\r?\n", 400)) {
            if (inArgs) {
                if (raw.startsWith("\t")) {
                    if (args.size() < MAX_ARGS) args.add(Text.note(raw.strip(), 200));
                    continue;
                }
                inArgs = false;
            }
            if (raw.startsWith("-- ")) continue;
            if (raw.equals("JVM arguments:")) {
                inArgs = true;
                continue;
            }
            int c = raw.indexOf(": ");
            if (c <= 0) continue;
            String k = raw.substring(0, c), v = raw.substring(c + 2).strip();
            switch (k) {
                case "Verdict" -> o.addProperty("verdict", Text.note(v, 200));
                case "Minecraft crash report or hs_err file found" ->
                        o.addProperty("crashFileFound", v.startsWith("yes"));
                case "Session started" -> time(o, "startedMs", v);
                case "Last sign of life" -> {
                    time(o, "lastAliveMs", v.replaceFirst(" .*$", ""));
                    heartbeat(o, v);
                }
                case "Server it was connected to" -> {
                    if (!v.equals("none recorded")) o.addProperty("server", Text.note(v, 80));
                }
                case "java", "os", "minecraft", "neoforge" -> o.addProperty(k, Text.note(v, 120));
                case "timeZone" -> {
                    String z = zoneId(v);
                    if (z != null) o.addProperty("timeZone", z);
                }
                case "maxMemoryMb", "processors" -> {
                    try {
                        o.addProperty(k, Math.max(0, Math.min(10_000_000L, Long.parseLong(v))));
                    } catch (NumberFormatException ignored) {
                    }
                }
                default -> {
                }
            }
        }
        if (!args.isEmpty()) o.add("jvmArgs", args);
        return o.size() == 0 ? null : o;
    }

    /**
     * What the panel and report.html show: {rows:[{label, text, ms?}], warnings:[...], jvmArgs:[...], from}. Built here once so
     * both look the same. ms (epoch millis) is set on time rows so the panel can show local time; text is UTC.
     */
    public static JsonObject view(JsonObject s) {
        JsonObject v = new JsonObject();
        JsonArray rows = new JsonArray(), warn = new JsonArray();
        long started = lng(s, "startedMs"), alive = lng(s, "lastAliveMs"), hb = lng(s, "heartbeatSec"), mem = lng(s, "maxMemoryMb");
        String verdict = str(s, "verdict");
        row(rows, "How it ended", verdict.isEmpty() ? "" : Character.toUpperCase(verdict.charAt(0)) + verdict.substring(1), 0);
        if (s.has("crashFileFound")) row(rows, "Minecraft crash report", s.get("crashFileFound").getAsBoolean()
                ? "Yes (attached below as a log)" : "None. The game was killed or froze, so Minecraft wrote nothing.", 0);
        if (started > 0) row(rows, "Game started", utc(started), started);
        long crash = lng(s, "crashMs"), received = lng(s, "receivedMs");
        boolean exact = crash > 0 && started > 0 && crash >= started && (received == 0 || crash <= received + 300_000);
        if (exact) row(rows, "Crashed at", utc(crash) + " (time of the crash report)", crash);
        else if (alive > 0)
            row(rows, "Last sign of life", utc(alive) + (hb > 0 ? " (the game checks in every " + hb + " s)" : ""), alive);
        if (exact) row(rows, "Ran for", IncidentReport.duration(crash - started), 0);
        else if (started > 0 && alive >= started)
            row(rows, "Ran for at least", IncidentReport.duration(alive - started), 0);
        row(rows, "Server it was on", str(s, "server"), 0);
        String mc = str(s, "minecraft"), neo = str(s, "neoforge");
        row(rows, "Game version", mc.isEmpty() ? "" : "Minecraft " + mc + (neo.isEmpty() ? "" : ", NeoForge " + neo), 0);
        row(rows, "Java", str(s, "java"), 0);
        row(rows, "Operating system", str(s, "os"), 0);
        if (mem > 0) row(rows, "Max memory", mem + " MiB", 0);
        if (lng(s, "processors") > 0) row(rows, "CPU threads", String.valueOf(lng(s, "processors")), 0);
        String tz = zoneId(str(s, "timeZone"));
        if (tz != null) {
            long at = crash > 0 ? crash : alive > 0 ? alive : started > 0 ? started : System.currentTimeMillis();
            String off = ZoneId.of(tz).getRules().getOffset(Instant.ofEpochMilli(at)).getId();
            row(rows, "Time zone", tz + " (UTC" + (off.equals("Z") ? "" : off) + ")", 0);
            v.addProperty("timeZone", tz);
        }
        if (mem > 0 && mem < 4096)
            warn.add("Only " + mem + " MiB of memory is allowed. Large modpacks usually need 6-8 GB; too little causes lag spikes and out-of-memory crashes.");
        if (hb >= 60 && !exact)
            warn.add("This player has an older CrashForensics version that checks in only every " + hb + " s, so the real end can be up to " + hb + " s after \"Last sign of life\".");
        v.add("rows", rows);
        v.add("warnings", warn);
        if (s.get("jvmArgs") instanceof JsonArray a) v.add("jvmArgs", a.deepCopy());
        v.addProperty("from", str(s, "from"));
        return v;
    }

    private static void row(JsonArray rows, String label, String text, long ms) {
        if (text == null || text.isEmpty()) return;
        JsonObject r = new JsonObject();
        r.addProperty("label", label);
        r.addProperty("text", text);
        if (ms > 0) r.addProperty("ms", ms);
        rows.add(r);
    }

    private static String utc(long ms) {
        return Instant.ofEpochMilli(ms).toString().replace('T', ' ').replaceFirst("\\.\\d+Z$", "Z").replace("Z", " UTC");
    }

    private static long lng(JsonObject o, String k) {
        try {
            return o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String str(JsonObject o, String k) {
        return o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    /**
     * A valid time zone id (e.g. "Europe/Berlin"), or null. Untrusted input: only what java.time accepts, cut to size.
     */
    public static String zoneId(String v) {
        if (v == null || v.isBlank() || v.length() > 60 || !v.matches("[A-Za-z0-9_+:/-]+")) return null;
        try {
            return ZoneId.of(v.strip()).getId();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void time(JsonObject o, String k, String v) {
        try {
            o.addProperty(k, Instant.parse(v).toEpochMilli());
        } catch (DateTimeParseException ignored) {
        }
    }

    /**
     * "... (heartbeat every 10 s)" -> heartbeatSec 10, so the panel can say how close "last sign of life" is to the end.
     */
    private static void heartbeat(JsonObject o, String v) {
        var m = Pattern.compile("heartbeat every (\\d{1,4}) s").matcher(v);
        if (m.find()) o.addProperty("heartbeatSec", Integer.parseInt(m.group(1)));
    }
}
