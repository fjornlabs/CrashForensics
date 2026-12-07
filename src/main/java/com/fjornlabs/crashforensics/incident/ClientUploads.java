package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.Redactor;
import com.google.gson.*;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Crash data sent by the companion mod. EVERYTHING in it is untrusted: the sender can claim any player, time or text.
 * It is validated, size-limited, redacted again, stored as plain log text (never executed) and clearly labelled as
 * coming from a client; the companion's own session report becomes the incident's "Game session" (session.json) instead. It is attached to the player's matching server-side incident if there is one, otherwise it
 * becomes an incident of its own (category "client").
 * <p>
 * Body (schema 1): { "schema":1, "player":{"name":"...","uuid":"..."}, "crashTimeMs":123, "server":"host",
 * "files":[ {"name":"crash-....txt","kind":"crash-report|hs-err|log|other","text":"..."} ],
 * optional: "kind":"crash|disconnect", "reason":"...", "sessionStartMs":123, "clientNowMs":123, "queuedMs":123 }
 * <p>Times are the client's own (from its log and files), so an upload that waited in the player's queue (server down)
 * still lands on the right incident. clientNowMs (the client's clock when sending) corrects a wrong client clock.
 * A "disconnect" upload (the game lost the connection, e.g. because the server crashed) only attaches its log to an
 * existing incident: the player's own disconnect, or a server crash / mass disconnect / health incident at that time;
 * it never creates one.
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

    /**
     * incidentId null = nothing stored (a disconnect upload that matched no incident).
     */
    public record Result(String incidentId, boolean matched, int files) {
    }

    public static final long MAX_SKEW_MS = 2L * 24 * 3600 * 1000;

    private final IncidentStore store;
    private final IncidentService service;
    private final LongSupplier clock;
    private final AtomicInteger seq = new AtomicInteger();

    public ClientUploads(IncidentStore store, IncidentService service, LongSupplier clock) {
        this.store = store;
        this.service = service;
        this.clock = clock;
    }

    /**
     * Throws Refused with a message safe to send back to the client.
     */
    public Result accept(JsonObject b) {
        long now = clock.getAsLong();
        if (b.get("schema") == null || !b.get("schema").isJsonPrimitive() || b.get("schema").getAsInt() != 1)
            throw new Refused("unsupported upload format");
        JsonObject pl = obj(b, "player");
        String name = str(pl, "name");
        if (!NAME.matcher(name).matches()) throw new Refused("bad player name");
        String uuid = str(pl, "uuid");
        if (!uuid.isEmpty() && !UUID_P.matcher(uuid).matches()) throw new Refused("bad player id");
        long crashMs;
        try {
            crashMs = b.get("crashTimeMs").getAsLong();
        } catch (RuntimeException e) {
            throw new Refused("bad crash time");
        }
        // the client's clock may be off: its "now" when sending tells by how much (ignored when absurd)
        long skew = 0;
        if (b.get("clientNowMs") instanceof JsonElement cn && cn.isJsonPrimitive()) {
            try {
                long d = now - cn.getAsLong();
                if (Math.abs(d) <= MAX_SKEW_MS) skew = d;
            } catch (RuntimeException ignored) {
            }
        }
        crashMs += skew;
        if (crashMs > now + 5 * 60_000L || crashMs < now - MAX_AGE_MS) throw new Refused("crash time is out of range");
        boolean disconnect = "disconnect".equals(str(b, "kind"));
        long sessionStart = 0;
        try {
            if (b.has("sessionStartMs")) sessionStart = b.get("sessionStartMs").getAsLong() + skew;
        } catch (RuntimeException ignored) {
        }
        if (sessionStart > crashMs || sessionStart < crashMs - 2L * 86_400_000L) sessionStart = 0;
        String reason = Text.note(str(b, "reason"), 300);
        if (!(b.get("files") instanceof JsonArray files) || files.isEmpty() || files.size() > MAX_FILES)
            throw new Refused("1 to " + MAX_FILES + " files expected");

        // validate and clean everything first, so nothing is stored if any part is bad
        record Clean(String name, String kind, String text) {
        }
        List<Clean> clean = new ArrayList<>();
        long total = 0;
        for (JsonElement e : files) {
            if (!(e instanceof JsonObject f)) throw new Refused("bad file entry");
            String kind = str(f, "kind");
            if (!KINDS.contains(kind)) throw new Refused("bad file kind");
            String text = str(f, "text");
            if (text.isBlank()) continue;
            if (text.length() > MAX_FILE_CHARS)
                throw new Refused("a file is too large (limit " + MAX_FILE_CHARS / 1000 + " k characters); send only its last part");
            total += text.length();
            if (total > MAX_TOTAL_CHARS) throw new Refused("upload is too large");
            clean.add(new Clean(Text.label(str(f, "name"), "file.log"), kind, redact(text)));
        }
        if (clean.isEmpty()) throw new Refused("no file had any text");

        // how to read this player's log times later (timeline): their time zone and how far their clock was off
        String zoneTag = SessionInfo.zoneId(str(b, "timeZone"));
        String timeTag = "[zone=" + (zoneTag == null ? "" : zoneTag) + " skew=" + skew + "] ";
        String id = findMatch(name, uuid, crashMs);
        if (id == null && disconnect) id = findServerIncident(name, crashMs, sessionStart);
        boolean matched = id != null;
        if (!matched && disconnect) return new Result(null, false, 0);   // a normal kick or leave: nothing to attach to
        if (!matched) id = createIncident(name, uuid, crashMs, Text.note(str(b, "server"), 80));
        String by = "client (" + name + ")";
        int n = 0;
        if (disconnect) {
            // the player's log from the time the connection broke: under their name, so several players' logs fit on one incident
            for (Clean c : clean) {
                String nm = "client-" + name + "-" + (c.name().equals("latest.log") ? "latest.log" : c.kind() + "-" + c.name());
                service.addLogText(id, nm, c.text(), by, timeTag + "client upload after a disconnect" + (reason.isEmpty() ? "" : ": " + reason));
                n++;
            }
            return new Result(id, true, n);
        }
        for (Clean c : clean) {
            // Our own session report becomes the incident's "Game session" section, not a log. Anything that does not parse stays a log.
            JsonObject session = c.name().equals(SessionInfo.FILE_NAME) ? SessionInfo.parse(c.text()) : null;
            if (session != null) {
                session.addProperty("receivedMs", now);
                // With a crash report, the client's crash time is that file's own time: exact, unlike the heartbeat.
                if (session.has("crashFileFound") && session.get("crashFileFound").getAsBoolean())
                    session.addProperty("crashMs", crashMs);
                session.addProperty("from", name);
                service.setSession(id, session);
            } else service.addLogText(id, panelName(c.kind(), c.name()), c.text(), by, timeTag + "client upload");
            n++;
        }
        // the player's time zone (also sent outside the session report) so the timeline can order their log lines
        String tz = SessionInfo.zoneId(str(b, "timeZone"));
        if (tz != null) {
            JsonObject s = store.readSession(id);
            if (s == null) {
                s = new JsonObject();
                s.addProperty("from", name);
                s.addProperty("receivedMs", now);
            }
            if (!s.has("timeZone")) {
                s.addProperty("timeZone", tz);
                service.setSession(id, s);
            }
        }
        return new Result(id, matched, n);
    }

    /**
     * Names shown in the panel: client-session-report.txt, client-latest.log, otherwise client-<kind>-<file>.
     */
    static String panelName(String kind, String name) {
        if (name.equals("session-report.txt")) return "client-session-report.txt";
        if (name.equals("latest.log")) return "client-latest.log";
        if (name.startsWith("asked-")) return "client-" + name;   // a log staff asked for: "client-asked-19-48-latest.log"
        return "client-" + kind + "-" + name;
    }

    /**
     * Newest incident of this player within the window around the crash time, nearest in time.
     */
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
                if (!same || "client".equals(v.category()) || "report".equals(v.category())) continue;
                long d = Math.abs(v.timeMs() - crashMs);
                if (d <= MATCH_WINDOW_MS && d < bestDelta) {
                    best = id;
                    bestDelta = d;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return best;
    }

    /**
     * For a disconnect upload with no incident of the player: an incident of the whole server at that time (a server
     * crash or unclean stop, a mass disconnect, a TPS drop or lag spike) within the window around the disconnect, or,
     * for a server crash, anywhere in the player's session (the crash time is when the server noticed, which can be later).
     */
    private String findServerIncident(String name, long disconnectMs, long sessionStartMs) {
        List<String> ids = store.ids();
        String best = null;
        long bestDelta = Long.MAX_VALUE;
        for (int i = ids.size() - 1; i >= 0 && i >= ids.size() - 200; i--) {
            String id = ids.get(i);
            try {
                String text = store.readIncident(id);
                if (text == null) continue;
                JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                IncidentView v = IncidentView.parse(id, o);
                if (v == null) continue;
                String cat = v.category() == null ? "" : v.category();
                boolean serverWide = cat.equals("server") || cat.equals("lag") || (cat.equals("health") && v.phase() != null && v.phase().matches("mass-disconnect|tps|tick-spikes|gc-pressure|cpu-high|memory-full"));
                if (!serverWide) continue;
                long d = Math.abs(v.timeMs() - disconnectMs);
                boolean near = d <= MATCH_WINDOW_MS;
                // server crashes also list who was online: then the whole session counts
                if (!near && cat.equals("server") && sessionStartMs > 0 && v.timeMs() >= sessionStartMs - 60_000L && v.timeMs() <= disconnectMs + MATCH_WINDOW_MS && wasOnline(o, name))
                    near = true;
                if (near && d < bestDelta) {
                    best = id;
                    bestDelta = d;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return best;
    }

    private static boolean wasOnline(JsonObject incident, String name) {
        if (!(incident.get("playersOnline") instanceof JsonArray a)) return false;
        for (JsonElement e : a) if (e.isJsonPrimitive() && e.getAsString().equalsIgnoreCase(name)) return true;
        return false;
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
            store.writeIncident(id, new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(o) + "\n");
        } catch (IOException e) {
            throw new Refused("could not store the upload");
        }
        return id;
    }

    /**
     * Line by line: IP addresses and home-folder names (Redactor), tokens and session ids. Keeps line breaks.
     */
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
