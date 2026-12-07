package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Server crashes become incidents. The game cannot record anything reliable while it is going down, so this looks at what
 * the last run left behind, at the next start:
 * <ul>
 *   <li>new crash-reports/crash-*-server.txt or *-fml.txt files: one incident each ("server" category), with the crash
 *       report, the end of that run's server log and any hs_err_pid*.log attached and analyzed;</li>
 *   <li>no crash report, but the session marker of the last run is still there (no clean stop): one incident saying the
 *       server was killed, ran out of memory or the host restarted, with the end of the log.</li>
 * </ul>
 * The marker (server-session.json) is written at start, refreshed every 30 s with who is online, and deleted on a clean
 * stop. Seen crash reports are remembered in server-crashes.json. Files here are the server's own; still redacted
 * (IP addresses, home-folder names) before they are stored. Bounded.
 */
public final class ServerCrashes {
    public static final String MARKER = "server-session.json", STATE = "server-crashes.json", ACTIONS = "server-actions.json";
    private static final int MAX_NEW = 5, MAX_SEEN = 500, LOG_TAIL_LINES = 400, MAX_PLAYERS = 100;
    private static final long MAX_REPORT_BYTES = 2_000_000, MAX_LOG_BYTES = 50_000_000, FIRST_RUN_DAYS = 7;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern DESCRIPTION = Pattern.compile("^Description: ([^\\r\\n]{1,200})", Pattern.MULTILINE);

    /**
     * What the previous run's marker said, read at start before it is overwritten. Null if it stopped cleanly.
     */
    public record Previous(long startMs, long lastAliveMs, List<String> players, double msptAvg, JsonObject actions) {
    }

    private ServerCrashes() {
    }

    // ---------------------------------------------------------------- marker (written by the mod while running)

    public static Previous readMarker(Path root) {
        try {
            Path f = root.resolve(MARKER);
            if (!Files.isRegularFile(f) || Files.size(f) > 100_000) return null;
            JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            List<String> players = new ArrayList<>();
            if (o.get("players") instanceof JsonArray a)
                for (JsonElement e : a) if (players.size() < MAX_PLAYERS) players.add(Text.note(e.getAsString(), 32));
            return new Previous(o.get("startMs").getAsLong(), o.get("lastAliveMs").getAsLong(), players, o.has("msptAvg") ? o.get("msptAvg").getAsDouble() : -1, readActions(root));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * What the online players did lately, saved every few seconds while the server runs (the in-memory lists are lost when
     * it goes down): {savedMs, players: {name: [{firstMs, wallMs, text, count}]}}. Null when missing or unreadable.
     */
    private static JsonObject readActions(Path root) {
        try {
            Path f = root.resolve(ACTIONS);
            if (!Files.isRegularFile(f) || Files.size(f) > 8_000_000) return null;
            return JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Writer thread: the players' recent actions (built on the server thread).
     */
    public static void writeActions(Path root, JsonObject actions) {
        try {
            SuspectsRunner.writeAtomic(root.resolve(ACTIONS), actions + "\n");
        } catch (IOException ignored) {
        }
    }

    /**
     * Each player's actions in the minutes before timeMs, in the incident's format ({agoMs, count?, spanMs?, text}).
     * Nothing when the save is older than the crash window (a save from an earlier run).
     */
    private static JsonObject actionsBefore(JsonObject saved, long timeMs) {
        JsonObject out = new JsonObject();
        if (saved == null || !(saved.get("players") instanceof JsonObject players)) return out;
        long savedMs = saved.has("savedMs") ? saved.get("savedMs").getAsLong() : 0;
        long keep = saved.has("keepMs") ? saved.get("keepMs").getAsLong() : 5 * 60_000L;
        if (savedMs < timeMs - keep || savedMs > timeMs + 10 * 60_000L) return out;
        for (var e : players.entrySet()) {
            if (!(e.getValue() instanceof JsonArray list) || out.size() >= MAX_PLAYERS) continue;
            JsonArray acts = new JsonArray();
            for (JsonElement x : list) {
                if (!(x instanceof JsonObject a) || !a.has("wallMs") || !a.has("text")) continue;
                long wall = a.get("wallMs").getAsLong(), first = a.has("firstMs") ? a.get("firstMs").getAsLong() : wall;
                if (wall > timeMs + 1000 || timeMs - wall > keep) continue;
                JsonObject j = new JsonObject();
                j.addProperty("agoMs", Math.max(0, timeMs - wall));
                int count = a.has("count") ? a.get("count").getAsInt() : 1;
                if (count > 1) {
                    j.addProperty("count", count);
                    j.addProperty("spanMs", wall - first);
                }
                j.addProperty("text", Text.note(a.get("text").getAsString(), 200));
                acts.add(j);
            }
            if (!acts.isEmpty()) out.add(Text.note(e.getKey(), 32), acts);
        }
        return out;
    }

    /**
     * Writer thread. players/mspt were collected on the server thread.
     */
    public static void writeMarker(Path root, long startMs, long nowMs, List<String> players, double msptAvg) {
        JsonObject o = new JsonObject();
        o.addProperty("startMs", startMs);
        o.addProperty("lastAliveMs", nowMs);
        JsonArray a = new JsonArray();
        for (String p : players) if (a.size() < MAX_PLAYERS) a.add(p);
        o.add("players", a);
        o.addProperty("msptAvg", Math.round(msptAvg * 10) / 10.0);
        try {
            SuspectsRunner.writeAtomic(root.resolve(MARKER), o + "\n");
        } catch (IOException ignored) {
        }
    }

    /**
     * True if this run wrote a server crash report (a crash also runs the normal shutdown, so the marker must stay).
     */
    public static boolean crashReportSince(Path gameDir, long sinceMs) {
        return crashReports(gameDir.resolve("crash-reports")).stream().anyMatch(p -> mtime(p) >= sinceMs);
    }

    public static void clearMarker(Path root) {
        try {
            Files.deleteIfExists(root.resolve(MARKER));
        } catch (IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- crash loops

    /**
     * Records how the last run ended (crashed or not, and how long it was up) in runs.json (the newest 20), and says whether
     * the server is in a crash loop: the last 3 runs all crashed within 10 minutes of starting, all within the last hour.
     * Reported at most once an hour. prev: the last run's marker (null = it stopped cleanly). Writer thread.
     */
    public static boolean recordRun(Path root, Previous prev, List<String> crashes, long nowMs) {
        Path f = root.resolve("runs.json");
        JsonObject state = new JsonObject();
        try {
            if (Files.isRegularFile(f) && Files.size(f) < 200_000) state = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException ignored) {
        }
        JsonArray runs = state.get("runs") instanceof JsonArray a ? a : new JsonArray();
        JsonObject r = new JsonObject();
        if (prev != null) {
            r.addProperty("startMs", prev.startMs());
            r.addProperty("endMs", prev.lastAliveMs());
        } else r.addProperty("endMs", nowMs);   // stopped cleanly: start time not kept, it only ends a streak
        r.addProperty("crashed", prev != null);
        if (!crashes.isEmpty()) r.addProperty("incident", crashes.get(crashes.size() - 1));
        runs.add(r);
        while (runs.size() > 20) runs.remove(0);
        state.add("runs", runs);
        boolean loop = runs.size() >= 3;
        for (int i = runs.size() - 3; loop && i < runs.size(); i++) {
            JsonObject x = runs.get(i).getAsJsonObject();
            long start = x.has("startMs") ? x.get("startMs").getAsLong() : 0, end = x.get("endMs").getAsLong();
            if (!x.get("crashed").getAsBoolean() || start <= 0 || end - start > 10 * 60_000L || nowMs - start > 60 * 60_000L) loop = false;
        }
        long last = state.has("loopReportedMs") ? state.get("loopReportedMs").getAsLong() : 0;
        if (loop && nowMs - last < 60 * 60_000L) loop = false;
        if (loop) state.addProperty("loopReportedMs", nowMs);
        try {
            SuspectsRunner.writeAtomic(f, state + "\n");
        } catch (IOException ignored) {
        }
        return loop;
    }

    // ---------------------------------------------------------------- the check at start

    /**
     * @param prev         the previous run's marker (null = it stopped cleanly or never ran with this version)
     * @param uncleanStops also create an incident when there is no crash report but the last run did not stop cleanly
     * @return the ids of the incidents created. Never throws.
     */
    public static List<String> check(Path gameDir, Path root, IncidentStore store, IncidentService service, Previous prev,
                                     boolean uncleanStops, long nowMs, Consumer<String> log) {
        List<String> created = new ArrayList<>();
        try {
            Path stateFile = root.resolve(STATE);
            boolean firstRun = !Files.isRegularFile(stateFile);
            Set<String> seen = readSeen(stateFile);
            List<Path> reports = crashReports(gameDir.resolve("crash-reports"));
            List<Path> fresh = new ArrayList<>();
            for (Path r : reports) {
                String n = r.getFileName().toString();
                if (seen.contains(n)) continue;
                seen.add(n);
                if (firstRun && mtime(r) < nowMs - FIRST_RUN_DAYS * 86_400_000L)
                    continue;   // first start: no old history
                fresh.add(r);
            }
            fresh.sort(Comparator.comparingLong(ServerCrashes::mtime));
            if (fresh.size() > MAX_NEW) {
                log.accept(fresh.size() + " new server crash reports; only the newest " + MAX_NEW + " become incidents");
                fresh = fresh.subList(fresh.size() - MAX_NEW, fresh.size());
            }
            for (Path r : fresh) {
                // the marker describes the last run only: use it for a crash report written during that run
                long t = mtime(r);
                Previous own = prev != null && t >= prev.startMs() && t <= prev.lastAliveMs() + 600_000 ? prev : null;
                String id = fromCrashReport(gameDir, r, store, service, own, log);
                if (id != null) created.add(id);
            }
            if (fresh.isEmpty() && prev != null && uncleanStops) {
                String id = fromUncleanStop(gameDir, store, service, prev, log);
                if (id != null) created.add(id);
            }
            writeSeen(stateFile, seen);
        } catch (RuntimeException e) {
            log.accept("server crash check failed: " + e.getClass().getSimpleName());
        }
        return created;
    }

    private static String fromCrashReport(Path gameDir, Path report, IncidentStore store, IncidentService service, Previous prev, Consumer<String> log) {
        try {
            long t = mtime(report);
            String text = Files.readString(report, StandardCharsets.UTF_8);
            Matcher m = DESCRIPTION.matcher(text);
            String what = m.find() ? Text.note(m.group(1), 200) : "unknown";
            boolean loading = report.getFileName().toString().endsWith("-fml.txt");
            String reason = loading ? "The server failed to start (mod loading error): " + what : "The server crashed: " + what;
            String id = createIncident(store, t, reason, prev, loading ? "loading" : "running");
            service.addLogText(id, "server-crash-report-" + report.getFileName(), ClientUploads.redact(text), "server", "server crash report");
            attachLogTail(gameDir, t, prev, service, id);
            attachHsErr(gameDir, prev != null ? prev.startMs() : t - 3_600_000L, service, id);
            log.accept("server crash recorded as incident " + id + " (" + report.getFileName() + ")");
            return id;
        } catch (IOException | RuntimeException e) {
            log.accept("could not record server crash " + report.getFileName() + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String fromUncleanStop(Path gameDir, IncidentStore store, IncidentService service, Previous prev, Consumer<String> log) {
        try {
            long t = prev.lastAliveMs();
            String id = createIncident(store, t, "The server stopped without a clean shutdown and wrote no crash report: it was killed, ran out of memory, froze and was restarted, or the host went down.", prev, "unclean");
            attachLogTail(gameDir, t, prev, service, id);
            attachHsErr(gameDir, prev.startMs(), service, id);
            log.accept("unclean server stop recorded as incident " + id);
            return id;
        } catch (IOException | RuntimeException e) {
            log.accept("could not record the unclean server stop: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String createIncident(IncidentStore store, long timeMs, String reason, Previous prev, String phase) throws IOException {
        String base = STAMP.format(Instant.ofEpochMilli(timeMs)) + "_server";
        String id = base;
        for (int i = 2; store.exists(id) && i < 100; i++) id = base + "_" + i;
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        o.addProperty("id", id);
        o.addProperty("time", Instant.ofEpochMilli(timeMs).toString());
        o.add("player", new JsonObject());
        o.addProperty("phase", phase);
        o.addProperty("reason", reason);
        o.addProperty("category", "server");
        o.addProperty("ambiguous", false);
        if (prev != null) {
            JsonObject srv = new JsonObject();
            if (prev.msptAvg() >= 0) srv.addProperty("msptAvg", prev.msptAvg());
            srv.addProperty("playersOnline", prev.players().size());
            o.add("server", srv);
            JsonArray pl = new JsonArray();
            prev.players().forEach(pl::add);
            o.add("playersOnline", pl);
            if (prev.lastAliveMs() >= prev.startMs())
                o.addProperty("serverUptimeMs", prev.lastAliveMs() - prev.startMs());
            JsonObject acts = actionsBefore(prev.actions(), timeMs);
            if (acts.size() > 0) o.add("playerActions", acts);
        }
        JsonArray notes = new JsonArray();
        notes.add("Recorded when the server started again" + (prev == null ? "." : "; the players listed were online at the last check (every 30 s) before it went down."));
        o.add("notes", notes);
        store.writeIncident(id, new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(o) + "\n");
        return id;
    }

    /**
     * The end of the server log of the run that went down: the rotated logs/*.log.gz written closest after the crash.
     */
    private static void attachLogTail(Path gameDir, long crashMs, Previous prev, IncidentService service, String id) {
        Path logs = gameDir.resolve("logs");
        long from = prev != null ? prev.startMs() : crashMs - 60_000;
        Optional<Path> best = list(logs, "*.log.gz").stream()
                .filter(p -> mtime(p) >= Math.max(from, crashMs - 60_000))
                .min(Comparator.comparingLong(ServerCrashes::mtime));
        if (best.isEmpty()) return;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(best.get()))) {
            Deque<String> tail = new ArrayDeque<>();
            StringBuilder line = new StringBuilder();
            long total = 0;
            int c;
            while ((c = in.read()) != -1 && total++ < MAX_LOG_BYTES) {
                if (c == '\n') {
                    tail.addLast(line.toString());
                    line.setLength(0);
                    if (tail.size() > LOG_TAIL_LINES) tail.removeFirst();
                } else if (line.length() < 4000) line.append((char) c);
            }
            if (line.length() > 0) {
                tail.addLast(line.toString());
                if (tail.size() > LOG_TAIL_LINES) tail.removeFirst();
            }
            if (tail.isEmpty()) return;
            String text = new String(String.join("\n", tail).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            service.addLogText(id, "server-log-before-crash-" + best.get().getFileName().toString().replace(".gz", ""), ClientUploads.redact(text), "server", "server log");
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void attachHsErr(Path gameDir, long fromMs, IncidentService service, String id) {
        list(gameDir, "hs_err_pid*.log").stream().filter(p -> mtime(p) >= fromMs).max(Comparator.comparingLong(ServerCrashes::mtime)).ifPresent(p -> {
            try {
                if (Files.size(p) > MAX_REPORT_BYTES) return;
                service.addLogText(id, "server-" + p.getFileName(), ClientUploads.redact(Files.readString(p, StandardCharsets.UTF_8)), "server", "JVM crash file");
            } catch (IOException | RuntimeException ignored) {
            }
        });
    }

    // ---------------------------------------------------------------- files

    private static List<Path> crashReports(Path dir) {
        List<Path> out = new ArrayList<>();
        for (Path p : list(dir, "crash-*.txt")) {
            String n = p.getFileName().toString();
            try {
                if ((n.endsWith("-server.txt") || n.endsWith("-fml.txt")) && Files.size(p) <= MAX_REPORT_BYTES)
                    out.add(p);
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    private static List<Path> list(Path dir, String glob) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (var ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p) && out.size() < 2000) out.add(p);
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static Set<String> readSeen(Path f) {
        Set<String> s = new LinkedHashSet<>();
        try {
            if (Files.isRegularFile(f) && Files.size(f) < 1_000_000
                    && JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)) instanceof JsonObject o && o.get("seen") instanceof JsonArray a)
                for (JsonElement e : a) s.add(e.getAsString());
        } catch (IOException | RuntimeException ignored) {
        }
        return s;
    }

    private static void writeSeen(Path f, Set<String> seen) {
        List<String> l = new ArrayList<>(seen);
        if (l.size() > MAX_SEEN) l = l.subList(l.size() - MAX_SEEN, l.size());
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        l.forEach(a::add);
        o.add("seen", a);
        try {
            SuspectsRunner.writeAtomic(f, o + "\n");
        } catch (IOException ignored) {
        }
    }
}
