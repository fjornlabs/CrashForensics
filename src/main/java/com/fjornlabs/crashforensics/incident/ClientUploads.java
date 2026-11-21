package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.Redactor;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Crash data sent by the companion mod. EVERYTHING in it is untrusted: the sender can claim any player, time or text.
 * It is validated, size-limited, redacted again, stored as plain log text (never executed) and clearly labelled as
 * coming from a client. It is attached to the player's matching server-side incident if there is one, otherwise it
 * becomes an incident of its own (category "client").
 *
 * Body (schema 1): { "schema":1, "player":{"name":"...","uuid":"..."}, "crashTimeMs":123, "server":"host",
 *   "files":[ {"name":"crash-....txt","kind":"crash-report|hs-err|log|other","text":"..."} ] }
 */
public final class ClientUploads {
    public static final int MAX_FILES = 6;
    public static final int MAX_FILE_CHARS = 1_500_000;
    public static final int MAX_TOTAL_CHARS = 4_000_000;
    public static final long MATCH_WINDOW_MS = 15L * 60 * 1000;
    private static final long MAX_AGE_MS = 14L * 24 * 3600 * 1000;
    private static final Set<String> KINDS = Set.of("crash-report", "hs-err", "log", "other");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern UUID_P = Pattern.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}");
    private static final Pattern SECRET = Pattern.compile("(?i)((?:access[_-]?token|session[_-]?id|accessToken|--accessToken)[=: ]+)\\S+");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    public record Result(String incidentId, boolean matched, int files) {}

    private final IncidentStore store;
    private final IncidentService service;
    private final LongSupplier clock;
    private final AtomicInteger seq = new AtomicInteger();

    public ClientUploads(IncidentStore store, IncidentService service, LongSupplier clock) {
        this.store = store; this.service = service; this.clock = clock;
    }

    /** Throws Refused with a message safe to send back to the client. */
    public Result accept(JsonObject b) {
        long now = clock.getAsLong();
        if (b.get("schema") == null || !b.get("schema").isJsonPrimitive() || b.get("schema").getAsInt() != 1) throw new Refused("unsupported upload format");
        JsonObject pl = obj(b, "player");
        String name = str(pl, "name");
        if (!NAME.matcher(name).matches()) throw new Refused("bad player name");
        String uuid = str(pl, "uuid");
        if (!uuid.isEmpty() && !UUID_P.matcher(uuid).matches()) throw new Refused("bad player id");
        long crashMs;
        try { crashMs = b.get("crashTimeMs").getAsLong(); } catch (RuntimeException e) { throw new Refused("bad crash time"); }
        if (crashMs > now + 5 * 60_000L || crashMs < now - MAX_AGE_MS) throw new Refused("crash time is out of range");
        if (!(b.get("files") instanceof JsonArray files) || files.isEmpty() || files.size() > MAX_FILES) throw new Refused("1 to " + MAX_FILES + " files expected");

        // validate and clean everything first, so nothing is stored if any part is bad
        record Clean(String name, String kind, String text) {}
        java.util.List<Clean> clean = new java.util.ArrayList<>();
        long total = 0;
        for (JsonElement e : files) {
            if (!(e instanceof JsonObject f)) throw new Refused("bad file entry");
            String kind = str(f, "kind");
            if (!KINDS.contains(kind)) throw new Refused("bad file kind");
            String text = str(f, "text");
            if (text.isBlank()) continue;
            if (text.length() > MAX_FILE_CHARS) throw new Refused("a file is too large (limit " + MAX_FILE_CHARS / 1000 + " k characters); send only its last part");
            total += text.length();
            if (total > MAX_TOTAL_CHARS) throw new Refused("upload is too large");
            clean.add(new Clean(Text.label(str(f, "name"), "file.log"), kind, redact(text)));
        }
        if (clean.isEmpty()) throw new Refused("no file had any text");

        String id = findMatch(name, uuid, crashMs);
        boolean matched = id != null;
        if (!matched) id = createIncident(name, uuid, crashMs, Text.note(str(b, "server"), 80));
        String by = "client (" + name + ")";
        int n = 0;
        for (Clean c : clean) {
            // Our own session report becomes the incident's "Game session" section, not a log. Anything that does not parse stays a log.
            JsonObject session = c.name().equals(SessionInfo.FILE_NAME) ? SessionInfo.parse(c.text()) : null;
            if (session != null) {
                session.addProperty("receivedMs", now);
                // With a crash report, the client's crash time is that file's own time: exact, unlike the heartbeat.
                if (session.has("crashFileFound") && session.get("crashFileFound").getAsBoolean()) session.addProperty("crashMs", crashMs);
                session.addProperty("from", name);
                service.setSession(id, session);
            } else service.addLogText(id, panelName(c.kind(), c.name()), c.text(), by, "client upload");
            n++;
        }
        return new Result(id, matched, n);
    }

    /** Names shown in the panel: client-session-report.txt, client-latest.log, otherwise client-<kind>-<file>. */
    static String panelName(String kind, String name) {
        if (name.equals("session-report.txt")) return "client-session-report.txt";
        if (name.equals("latest.log")) return "client-latest.log";
        return "client-" + kind + "-" + name;
    }

    /** Newest incident of this player within the window around the crash time, nearest in time. */
    private String findMatch(String name, String uuid, long crashMs) {
        List<String> ids = store.ids();
        String best = null;
        long bestDelta = Long.MAX_VALUE;
        for (int i = ids.size() - 1; i >= 0 && i >= ids.size() - 200; i--) {
            String id = ids.get(i);
            try {
                String text = store.readIncident(id);
                if (text == null) continue;
                IncidentView v = IncidentView.parse(id, JsonParser.parseString(text).getAsJsonObject());
                if (v == null) continue;
                // name OR uuid: on an offline-mode server the server-side uuid differs from the player's real profile uuid
                boolean same = v.name().equalsIgnoreCase(name) || (!uuid.isEmpty() && v.uuid() != null && v.uuid().replace("-", "").equalsIgnoreCase(uuid.replace("-", "")));
                if (!same || "client".equals(v.category())) continue;
                long d = Math.abs(v.timeMs() - crashMs);
                if (d <= MATCH_WINDOW_MS && d < bestDelta) { best = id; bestDelta = d; }
            } catch (RuntimeException ignored) { }
        }
        return best;
    }

    private String createIncident(String name, String uuid, long crashMs, String server) {
        String id = STAMP.format(Instant.ofEpochMilli(crashMs)) + "_" + name + "_c" + (seq.incrementAndGet() % 1000);
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        o.addProperty("id", id);
        o.addProperty("time", Instant.ofEpochMilli(crashMs).toString());
        JsonObject p = new JsonObject();
        p.addProperty("name", name);
        if (!uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        o.addProperty("phase", "unknown");
        o.addProperty("reason", "The player's game reported a crash; the server saw no matching disconnect." + (server.isEmpty() ? "" : " (client says it was connected to " + server + ")"));
        o.addProperty("category", "client");
        o.addProperty("ambiguous", false);
        JsonArray notes = new JsonArray();
        notes.add("Created from data the player's game sent. The player name, time and text are claims made by the sender, not checked by the server.");
        o.add("notes", notes);
        try {
            store.writeIncident(id, new com.google.gson.GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(o) + "\n");
        } catch (java.io.IOException e) {
            throw new Refused("could not store the upload");
        }
        return id;
    }

    /** Line by line: IP addresses and home-folder names (Redactor), tokens and session ids. Keeps line breaks. */
    public static String redact(String text) {
        StringBuilder sb = new StringBuilder(Math.min(text.length(), MAX_FILE_CHARS) + 64);
        for (String line : text.split("\\r?\\n", -1)) {
            String c = Redactor.clean(line, 4000);
            c = JWT.matcher(c).replaceAll("<token>");
            c = SECRET.matcher(c).replaceAll("$1<token>");
            if (!line.isEmpty() && Character.isWhitespace(line.charAt(0))) c = "\t" + c;
            sb.append(c).append('\n');
        }
        return sb.toString();
    }

    private static JsonObject obj(JsonObject o, String k) {
        JsonElement e = o.get(k);
        if (e instanceof JsonObject j) return j;
        throw new Refused("missing " + k);
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }
}
