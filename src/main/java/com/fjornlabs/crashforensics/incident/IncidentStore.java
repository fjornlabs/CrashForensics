package com.fjornlabs.crashforensics.incident;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Everything stored per incident, in its own folder: crash-forensics/incidents/&lt;id&gt;/
 * <pre>
 *   incident.json     written once when the incident is recorded
 *   ticket-links.json ticket transcript links (Ticket King etc.)
 *   notes.json        staff notes
 *   logs.json         list of attached logs; the logs themselves are in logs/
 *   analysis.json     analyzer results for the attached logs
 *   session.json      the player's game session (from the client companion's session report), if one was sent
 *   report.html       standalone report, rebuilt whenever something above changes
 * </pre>
 * No Minecraft classes. All public methods are safe to call from any thread (one lock; each call is small file IO,
 * except attaching a log of up to 8 MB). Every id and name coming from outside is validated before it touches a path.
 */
public final class IncidentStore {
    public record Link(String url, String addedBy, long atMs) {}
    public record Note(String id, String author, long createdMs, long editedMs, String editedBy, String text) {}
    public record LogInfo(String file, String name, String addedBy, long atMs, int chars, boolean truncated, String source) {}
    public record Counts(int links, int notes, int logs) {}
    public record StatusChange(String status, String by, long atMs) {}
    public static final List<String> STATUSES = List.of("new", "investigating", "resolved", "false_positive");
    public static final int MAX_STATUS_HISTORY = 50;
    public record SeverityOverride(String severity, String by, long atMs) {}
    public static final List<String> SEVERITIES = List.of("critical", "high", "medium", "low");

    public static final int MAX_LINKS = 10;
    public static final int MAX_NOTES = 100;
    public static final int MAX_NOTE_CHARS = 4000;
    public static final int MAX_LOGS = 10;
    public static final int MAX_LOG_CHARS = 8_000_000;
    public static final int MAX_LOGS_TOTAL_CHARS = 24_000_000;
    private static final long MAX_JSON_BYTES = 1_048_576;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,119}");
    private static final Pattern LOG_FILE = Pattern.compile("[0-9]{1,3}_[A-Za-z0-9_.-]{1,64}");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    private final Path dir;
    private final Consumer<String> warn;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Object lock = new Object();
    private final Map<String, Counts> counts = new ConcurrentHashMap<>();
    private final Map<String, List<StatusChange>> statuses = new ConcurrentHashMap<>();
    private final Map<String, SeverityOverride> severities = new ConcurrentHashMap<>();
    private final Map<String, Integer> ranks = new ConcurrentHashMap<>();

    public IncidentStore(Path dir, Consumer<String> warn) {
        this.dir = dir.toAbsolutePath().normalize();
        this.warn = warn;
    }

    public Path root() { return dir; }

    public static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }

    // ------------------------------------------------------------------ incidents

    public Path folder(String id) {
        if (!validId(id)) throw new Refused("That is not a valid incident name.");
        Path p = dir.resolve(id).normalize();
        if (!p.startsWith(dir) || p.equals(dir)) throw new Refused("That is not a valid incident name.");
        return p;
    }

    public boolean exists(String id) {
        return validId(id) && Files.isRegularFile(folder(id).resolve("incident.json"));
    }

    private void require(String id) {
        if (!exists(id)) throw new Refused("That incident no longer exists.");
    }

    /** Creates the folder and writes incident.json atomically. */
    public void writeIncident(String id, String json) throws IOException {
        synchronized (lock) {
            Path f = folder(id);
            Files.createDirectories(f);
            writeAtomic(f.resolve("incident.json"), json);
        }
    }

    /** Raw incident.json text, or null if missing or over 1 MB. */
    public String readIncident(String id) {
        synchronized (lock) {
            if (!exists(id)) return null;
            try {
                Path p = folder(id).resolve("incident.json");
                if (Files.size(p) > MAX_JSON_BYTES) return null;
                return Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return null;
            }
        }
    }

    /** All incident ids, oldest first (ids start with a UTC timestamp). Folders without incident.json are ignored. */
    public List<String> ids() {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory).forEach(p -> {
                String n = p.getFileName().toString();
                if (validId(n) && Files.isRegularFile(p.resolve("incident.json"))) out.add(n);
            });
        } catch (IOException e) {
            warn.accept("could not list incidents: " + e.getMessage());
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    // ------------------------------------------------------------------ ticket links

    public List<Link> links(String id) {
        synchronized (lock) {
            require(id);
            return readLinks(id);
        }
    }

    public Link addLink(String id, String url, String by, long nowMs) {
        synchronized (lock) {
            require(id);
            String clean = UrlCheck.httpsUrl(url);
            if (clean == null) throw new Refused("That is not a usable link. Paste the full https:// address of the ticket transcript.");
            List<Link> list = readLinks(id);
            for (Link l : list) if (l.url().equals(clean)) throw new Refused("That link is already on this incident.");
            if (list.size() >= MAX_LINKS) throw new Refused("This incident already has " + MAX_LINKS + " links.");
            Link l = new Link(clean, clip(by, 32), nowMs);
            list.add(l);
            saveLinks(id, list);
            return l;
        }
    }

    public boolean removeLink(String id, String url) {
        synchronized (lock) {
            require(id);
            List<Link> list = readLinks(id);
            if (!list.removeIf(l -> l.url().equals(url == null ? "" : url.strip()))) return false;
            saveLinks(id, list);
            return true;
        }
    }

    private List<Link> readLinks(String id) {
        List<Link> out = new ArrayList<>();
        for (JsonElement e : readArray(folder(id).resolve("ticket-links.json"))) {
            try {
                JsonObject o = e.getAsJsonObject();
                String u = UrlCheck.httpsUrl(o.get("url").getAsString());
                if (u != null && out.size() < MAX_LINKS) out.add(new Link(u, clip(o.get("addedBy").getAsString(), 32), o.get("atMs").getAsLong()));
            } catch (RuntimeException ignored) { }
        }
        return out;
    }

    private void saveLinks(String id, List<Link> list) {
        JsonArray a = new JsonArray();
        for (Link l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("url", l.url()); o.addProperty("addedBy", l.addedBy()); o.addProperty("atMs", l.atMs());
            a.add(o);
        }
        writeArray(folder(id).resolve("ticket-links.json"), a);
        counts.remove(id);
    }

    // ------------------------------------------------------------------ notes

    public List<Note> notes(String id) {
        synchronized (lock) {
            require(id);
            return readNotes(id);
        }
    }

    public Note addNote(String id, String author, String text, long nowMs) {
        synchronized (lock) {
            require(id);
            String t = Text.note(text, MAX_NOTE_CHARS);
            if (t.isEmpty()) throw new Refused("Type something first.");
            List<Note> list = readNotes(id);
            if (list.size() >= MAX_NOTES) throw new Refused("This incident already has " + MAX_NOTES + " notes. Edit or delete one.");
            Note n = new Note(UUID.randomUUID().toString().substring(0, 8), clip(author, 32), nowMs, 0, "", t);
            list.add(n);
            saveNotes(id, list);
            return n;
        }
    }

    public Note editNote(String id, String noteId, String text, String by, long nowMs) {
        synchronized (lock) {
            require(id);
            String t = Text.note(text, MAX_NOTE_CHARS);
            if (t.isEmpty()) throw new Refused("A note cannot be empty. Delete it instead.");
            List<Note> list = readNotes(id);
            for (int i = 0; i < list.size(); i++) {
                Note n = list.get(i);
                if (n.id().equals(noteId)) {
                    Note e = new Note(n.id(), n.author(), n.createdMs(), nowMs, clip(by, 32), t);
                    list.set(i, e);
                    saveNotes(id, list);
                    return e;
                }
            }
            throw new Refused("That note no longer exists.");
        }
    }

    public boolean deleteNote(String id, String noteId) {
        synchronized (lock) {
            require(id);
            List<Note> list = readNotes(id);
            if (!list.removeIf(n -> n.id().equals(noteId))) return false;
            saveNotes(id, list);
            return true;
        }
    }

    private List<Note> readNotes(String id) {
        List<Note> out = new ArrayList<>();
        for (JsonElement e : readArray(folder(id).resolve("notes.json"))) {
            try {
                JsonObject o = e.getAsJsonObject();
                if (out.size() >= MAX_NOTES) break;
                out.add(new Note(clip(o.get("id").getAsString(), 16), clip(o.get("author").getAsString(), 32), o.get("createdMs").getAsLong(),
                        o.has("editedMs") ? o.get("editedMs").getAsLong() : 0, o.has("editedBy") ? clip(o.get("editedBy").getAsString(), 32) : "",
                        Text.note(o.get("text").getAsString(), MAX_NOTE_CHARS)));
            } catch (RuntimeException ignored) { }
        }
        return out;
    }

    private void saveNotes(String id, List<Note> list) {
        JsonArray a = new JsonArray();
        for (Note n : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", n.id()); o.addProperty("author", n.author()); o.addProperty("createdMs", n.createdMs());
            o.addProperty("editedMs", n.editedMs()); o.addProperty("editedBy", n.editedBy()); o.addProperty("text", n.text());
            a.add(o);
        }
        writeArray(folder(id).resolve("notes.json"), a);
        counts.remove(id);
    }

    // ------------------------------------------------------------------ attached logs

    public List<LogInfo> logs(String id) {
        synchronized (lock) {
            require(id);
            return readLogs(id);
        }
    }

    /** Stores the log text (already cut to MAX_LOG_CHARS by the caller) inside the incident folder. */
    public LogInfo addLog(String id, String name, String text, String by, String source, boolean truncated, long nowMs) {
        synchronized (lock) {
            require(id);
            if (text == null || text.isBlank()) throw new Refused("That log is empty.");
            if (text.length() > MAX_LOG_CHARS) throw new Refused("That log is too large.");
            List<LogInfo> list = readLogs(id);
            if (list.size() >= MAX_LOGS) throw new Refused("This incident already has " + MAX_LOGS + " logs. Remove one first.");
            long total = text.length();
            int maxN = 0;
            for (LogInfo l : list) { total += l.chars(); maxN = Math.max(maxN, Integer.parseInt(l.file().substring(0, l.file().indexOf('_')))); }
            if (total > MAX_LOGS_TOTAL_CHARS) throw new Refused("The logs on this incident would be too large in total. Remove one first.");
            String label = Text.label(name, "log.txt");
            String file = (maxN + 1) + "_" + label;
            Path logsDir = folder(id).resolve("logs");
            try {
                Files.createDirectories(logsDir);
                writeAtomic(logsDir.resolve(file), text);
            } catch (IOException e) {
                throw new Refused("Could not save the log (disk problem; see the server log).");
            }
            LogInfo info = new LogInfo(file, label, clip(by, 32), nowMs, text.length(), truncated, clip(source, 40));
            list.add(info);
            saveLogs(id, list);
            return info;
        }
    }

    public boolean removeLog(String id, String file) {
        synchronized (lock) {
            require(id);
            List<LogInfo> list = readLogs(id);
            if (!list.removeIf(l -> l.file().equals(file))) return false;
            try { Files.deleteIfExists(folder(id).resolve("logs").resolve(file)); } catch (IOException e) { warn.accept("could not delete a log file: " + e.getMessage()); }
            saveLogs(id, list);
            JsonArray keep = new JsonArray();
            for (JsonElement e : readAnalysis(id)) {
                try { if (!e.getAsJsonObject().get("file").getAsString().equals(file)) keep.add(e); } catch (RuntimeException ignored) { }
            }
            writeArray(folder(id).resolve("analysis.json"), keep);
            ranks.remove(id);
            return true;
        }
    }

    /** The stored log text, or null. The file name must be one listed for this incident. */
    public String readLog(String id, String file) {
        synchronized (lock) {
            require(id);
            if (file == null || !LOG_FILE.matcher(file).matches()) return null;
            boolean listed = readLogs(id).stream().anyMatch(l -> l.file().equals(file));
            if (!listed) return null;
            try {
                return Files.readString(folder(id).resolve("logs").resolve(file), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return null;
            }
        }
    }

    private List<LogInfo> readLogs(String id) {
        List<LogInfo> out = new ArrayList<>();
        for (JsonElement e : readArray(folder(id).resolve("logs.json"))) {
            try {
                JsonObject o = e.getAsJsonObject();
                String file = o.get("file").getAsString();
                if (!LOG_FILE.matcher(file).matches() || out.size() >= MAX_LOGS) continue;
                out.add(new LogInfo(file, clip(o.get("name").getAsString(), 60), clip(o.get("addedBy").getAsString(), 32), o.get("atMs").getAsLong(),
                        o.get("chars").getAsInt(), o.has("truncated") && o.get("truncated").getAsBoolean(), clip(o.has("source") ? o.get("source").getAsString() : "", 40)));
            } catch (RuntimeException ignored) { }
        }
        return out;
    }

    private void saveLogs(String id, List<LogInfo> list) {
        JsonArray a = new JsonArray();
        for (LogInfo l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("file", l.file()); o.addProperty("name", l.name()); o.addProperty("addedBy", l.addedBy()); o.addProperty("atMs", l.atMs());
            o.addProperty("chars", l.chars()); o.addProperty("truncated", l.truncated()); o.addProperty("source", l.source());
            a.add(o);
        }
        writeArray(folder(id).resolve("logs.json"), a);
        counts.remove(id);
    }

    // ------------------------------------------------------------------ analysis and report

    /** Array of {file, name, atMs, report:{...}} written by the service. */
    public JsonArray readAnalysis(String id) {
        synchronized (lock) {
            require(id);
            return readArray(folder(id).resolve("analysis.json"));
        }
    }

    /** The parsed client session report, or null if none was sent. */
    public JsonObject readSession(String id) {
        synchronized (lock) {
            require(id);
            Path p = folder(id).resolve("session.json");
            try {
                if (!Files.isRegularFile(p) || Files.size(p) > MAX_JSON_BYTES) return null;
                JsonElement e = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8));
                return e.isJsonObject() ? e.getAsJsonObject() : null;
            } catch (IOException | RuntimeException e) {
                warn.accept("session.json in " + id + " could not be read (" + e.getClass().getSimpleName() + ")");
                return null;
            }
        }
    }

    public void writeSession(String id, JsonObject session) {
        synchronized (lock) {
            require(id);
            String text = gson.toJson(session) + "\n";
            if (text.length() > MAX_JSON_BYTES) throw new Refused("session report is too large");
            try { writeAtomic(folder(id).resolve("session.json"), text); }
            catch (IOException e) { throw new Refused("Could not save (disk problem; see the server log)."); }
        }
    }

    public void writeAnalysis(String id, JsonArray analysis) {
        synchronized (lock) {
            require(id);
            writeArray(folder(id).resolve("analysis.json"), analysis);
            ranks.remove(id);
        }
    }

    /** Best probable-cause rank over the attached logs' analysis (0 critical, 1 error, 2 warn, 9 none). Cached. */
    public int analysisRank(String id) {
        Integer c = ranks.get(id);
        if (c != null) return c;
        synchronized (lock) {
            if (!exists(id)) return 9;
            int best = 9;
            for (JsonElement e : readArray(folder(id).resolve("analysis.json"))) {
                try {
                    for (JsonElement f : e.getAsJsonObject().getAsJsonObject("report").getAsJsonArray("root")) {
                        String sv = f.getAsJsonObject().get("severity").getAsString();
                        best = Math.min(best, sv.equals("critical") ? 0 : sv.equals("error") ? 1 : sv.equals("warn") ? 2 : 9);
                    }
                } catch (RuntimeException ignored) { }
            }
            ranks.put(id, best);
            return best;
        }
    }

    public void writeReport(String id, String html) {
        synchronized (lock) {
            require(id);
            try {
                writeAtomic(folder(id).resolve("report.html"), html);
            } catch (IOException e) {
                warn.accept("could not write report for " + id + ": " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ case status

    /** Current status ("new" when never set). */
    public String status(String id) {
        List<StatusChange> h = statusHistory(id);
        return h.isEmpty() ? "new" : h.get(h.size() - 1).status();
    }

    /** Status changes, oldest first (at most MAX_STATUS_HISTORY). */
    public List<StatusChange> statusHistory(String id) {
        List<StatusChange> cached = statuses.get(id);
        if (cached != null) return cached;
        synchronized (lock) {
            if (!exists(id)) return List.of();
            List<StatusChange> out = new ArrayList<>();
            for (JsonElement e : readArray(folder(id).resolve("status.json"))) {
                try {
                    JsonObject o = e.getAsJsonObject();
                    String st = o.get("status").getAsString();
                    if (STATUSES.contains(st) && out.size() < MAX_STATUS_HISTORY) out.add(new StatusChange(st, clip(o.get("by").getAsString(), 32), o.get("atMs").getAsLong()));
                } catch (RuntimeException ignored) { }
            }
            List<StatusChange> frozen = List.copyOf(out);
            statuses.put(id, frozen);
            return frozen;
        }
    }

    public void setStatus(String id, String status, String by, long nowMs) {
        if (!STATUSES.contains(status)) throw new Refused("unknown status");
        synchronized (lock) {
            require(id);
            List<StatusChange> h = new ArrayList<>(statusHistory(id));
            if (!h.isEmpty() && h.get(h.size() - 1).status().equals(status)) return;
            h.add(new StatusChange(status, clip(by, 32), nowMs));
            while (h.size() > MAX_STATUS_HISTORY) h.remove(0);
            JsonArray a = new JsonArray();
            for (StatusChange c : h) {
                JsonObject o = new JsonObject();
                o.addProperty("status", c.status()); o.addProperty("by", c.by()); o.addProperty("atMs", c.atMs());
                a.add(o);
            }
            writeArray(folder(id).resolve("status.json"), a);
            statuses.remove(id);
        }
    }

    // ------------------------------------------------------------------ manual severity

    /** Staff-chosen severity, or null when the automatic rating applies. */
    public SeverityOverride severity(String id) {
        SeverityOverride c = severities.get(id);
        if (c != null) return c.severity().isEmpty() ? null : c;
        synchronized (lock) {
            if (!exists(id)) return null;
            SeverityOverride v = new SeverityOverride("", "", 0);
            try {
                Path p = folder(id).resolve("severity.json");
                if (Files.isRegularFile(p) && Files.size(p) < 10_000) {
                    JsonObject o = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
                    String sv = o.get("severity").getAsString();
                    if (SEVERITIES.contains(sv)) v = new SeverityOverride(sv, clip(o.get("by").getAsString(), 32), o.get("atMs").getAsLong());
                }
            } catch (IOException | RuntimeException ignored) { }
            severities.put(id, v);
            return v.severity().isEmpty() ? null : v;
        }
    }

    /** severity = one of SEVERITIES, or "auto" / "" to go back to the automatic rating. */
    public void setSeverity(String id, String severity, String by, long nowMs) {
        boolean auto = severity == null || severity.isEmpty() || severity.equals("auto");
        if (!auto && !SEVERITIES.contains(severity)) throw new Refused("unknown severity");
        synchronized (lock) {
            require(id);
            Path p = folder(id).resolve("severity.json");
            try {
                if (auto) Files.deleteIfExists(p);
                else {
                    JsonObject o = new JsonObject();
                    o.addProperty("severity", severity); o.addProperty("by", clip(by, 32)); o.addProperty("atMs", nowMs);
                    writeAtomic(p, gson.toJson(o) + "\n");
                }
            } catch (IOException e) {
                throw new Refused("Could not save (disk problem; see the server log).");
            }
            severities.remove(id);
        }
    }

    public Counts counts(String id) {
        Counts c = counts.get(id);
        if (c != null) return c;
        synchronized (lock) {
            if (!exists(id)) return new Counts(0, 0, 0);
            c = new Counts(readLinks(id).size(), readNotes(id).size(), readLogs(id).size());
            counts.put(id, c);
            return c;
        }
    }

    // ------------------------------------------------------------------ pruning

    /**
     * Deletes whole incident folders. Order: older than maxAgeDays (0 = no age limit), then the oldest while there are more than
     * maxFolders or more than maxBytes in total. Folders with staff notes go last: they are only removed if the limits cannot
     * be met otherwise (the age limit never removes them).
     * @return number of folders deleted
     */
    public int prune(int maxFolders, long maxBytes, int maxAgeDays, long nowMs) {
        synchronized (lock) {
            List<String> ids = ids();
            Map<String, Long> size = new java.util.HashMap<>();
            Map<String, Boolean> protectedNotes = new java.util.HashMap<>();
            long total = 0;
            for (String id : ids) {
                long s = folderSize(folder(id));
                size.put(id, s);
                total += s;
                protectedNotes.put(id, !readNotes(id).isEmpty());
            }
            int deleted = 0;
            List<String> left = new ArrayList<>(ids);
            if (maxAgeDays > 0) {
                long cutoff = nowMs - maxAgeDays * 86_400_000L;
                for (String id : new ArrayList<>(left)) {
                    if (!protectedNotes.get(id) && timeOf(id) < cutoff && delete(id)) { left.remove(id); total -= size.get(id); deleted++; }
                }
            }
            for (int pass = 0; pass < 2; pass++) {
                for (String id : new ArrayList<>(left)) {
                    if (left.size() <= maxFolders && total <= maxBytes) break;
                    if (left.size() <= 1) break;
                    if (pass == 0 && protectedNotes.get(id)) continue;
                    if (delete(id)) { left.remove(id); total -= size.get(id); deleted++; }
                }
            }
            return deleted;
        }
    }

    private long timeOf(String id) {
        try {
            return LocalDateTime.parse(id.substring(0, 16), STAMP).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (RuntimeException e) {
            try { return Files.getLastModifiedTime(folder(id)).toMillis(); } catch (IOException | RuntimeException ex) { return Long.MAX_VALUE; }
        }
    }

    /** Removes a whole incident folder (used when a client-only incident is merged into a server incident). */
    public boolean deleteIncident(String id) { synchronized (lock) { return validId(id) && Files.isDirectory(folder(id)) && delete(id); } }

    private boolean delete(String id) {
        Path f = folder(id);
        try (Stream<Path> s = Files.walk(f)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            counts.remove(id);
            statuses.remove(id);
            severities.remove(id);
            ranks.remove(id);
            return true;
        } catch (IOException e) {
            warn.accept("could not delete old incident " + id + ": " + e.getMessage());
            return false;
        }
    }

    private static long folderSize(Path f) {
        try (Stream<Path> s = Files.walk(f)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> { try { return Files.size(p); } catch (IOException e) { return 0; } }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ file helpers

    private JsonArray readArray(Path p) {
        try {
            if (!Files.isRegularFile(p) || Files.size(p) > MAX_JSON_BYTES * 2) return new JsonArray();
            JsonElement e = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8));
            return e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
        } catch (IOException | RuntimeException e) {
            warn.accept(p.getFileName() + " in an incident folder could not be read (" + e.getClass().getSimpleName() + "); treating it as empty");
            return new JsonArray();
        }
    }

    private void writeArray(Path p, JsonArray a) {
        try {
            writeAtomic(p, gson.toJson(a) + "\n");
        } catch (IOException e) {
            throw new Refused("Could not save (disk problem; see the server log).");
        }
    }

    private static void writeAtomic(Path dst, String content) throws IOException {
        Path tmp = dst.resolveSibling(dst.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String clip(String s, int max) {
        String t = s == null ? "" : s;
        return t.length() > max ? t.substring(0, max) : t;
    }
}
