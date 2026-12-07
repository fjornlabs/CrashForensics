package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentCode;
import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Everything stored per incident, in its own folder: crash-forensics/incidents/&lt;id&gt;/
 * <pre>
 *   incident.json     written once when the incident is recorded
 *   ticket-links.json ticket transcript links (Ticket King etc.)
 *   notes.json        staff notes
 *   logs.json         list of attached logs; the logs themselves are in logs/
 *   analysis.json     analyzer results for the attached logs
 *   status.json       status (new, investigating, resolved, false positive) and its history
 *   severity.json     a severity set by staff, if any
 *   session.json      the player's game session (from the client companion's session report), if one was sent
 *   report.html       standalone report, rebuilt whenever something above changes
 * </pre>
 * All public methods are safe to call from any thread (one lock; each call is small file IO,
 * except attaching a log of up to 8 MB). Every id and name coming from outside is validated before it touches a path.
 */
public final class IncidentStore {
    public record Link(String url, String addedBy, long atMs) {
    }

    public record Note(String id, String author, long createdMs, long editedMs, String editedBy, String text) {
    }

    public record LogInfo(String file, String name, String addedBy, long atMs, int chars, boolean truncated,
                          String source) {
    }

    /**
     * A log's source as people read it: without the time hints for the timeline ("[zone=... skew=...]").
     */
    public static String shownSource(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s*\\[zone=[^\\]]*\\]\\s*", " ").strip();
        return t.length() > 60 ? t.substring(0, 59) + "\u2026" : t;
    }

    public record Counts(int links, int notes, int logs) {
    }

    public record StatusChange(String status, String by, long atMs) {
    }

    public static final List<String> STATUSES = List.of("new", "investigating", "resolved", "false_positive");
    public static final int MAX_STATUS_HISTORY = 50;

    public record SeverityOverride(String severity, String by, long atMs) {
    }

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

    public Path root() {
        return dir;
    }

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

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

    /**
     * Creates the folder and writes incident.json atomically.
     */
    public void writeIncident(String id, String json) throws IOException {
        synchronized (lock) {
            Path f = folder(id);
            Files.createDirectories(f);
            writeAtomic(f.resolve("incident.json"), json);
        }
    }

    /**
     * Raw incident.json text, or null if missing or over 1 MB.
     */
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

    /**
     * All incident ids, oldest first (ids start with a UTC timestamp). Folders without incident.json are ignored.
     */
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
            if (clean == null)
                throw new Refused("That is not a usable link. Paste the full https:// address of the ticket transcript.");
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
                if (u != null && out.size() < MAX_LINKS)
                    out.add(new Link(u, clip(o.get("addedBy").getAsString(), 32), o.get("atMs").getAsLong()));
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    private void saveLinks(String id, List<Link> list) {
        JsonArray a = new JsonArray();
        for (Link l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("url", l.url());
            o.addProperty("addedBy", l.addedBy());
            o.addProperty("atMs", l.atMs());
            a.add(o);
        }
        writeArray(folder(id).resolve("ticket-links.json"), a);
        counts.remove(id);
    }

    // ------------------------------------------------------------------ Discord tickets (discord-tickets.json)

    public static final int MAX_TICKETS = 5, MAX_TICKET_MESSAGES = 300;

    /**
     * The Discord tickets linked to this incident: [{guild, channel, name, linkedBy, linkedAtMs, closedAtMs?, messages:[...]}].
     */
    public JsonArray tickets(String id) {
        synchronized (lock) {
            require(id);
            return readArray(folder(id).resolve("discord-tickets.json"));
        }
    }

    /**
     * Links a ticket channel (once). Returns false if it was already linked.
     */
    public boolean linkTicket(String id, String guild, String channel, String name, String by, long nowMs, JsonArray earlier) {
        synchronized (lock) {
            require(id);
            JsonArray a = readArray(folder(id).resolve("discord-tickets.json"));
            for (JsonElement e : a) if (e instanceof JsonObject o && channel.equals(str(o, "channel"))) return false;
            if (a.size() >= MAX_TICKETS)
                throw new Refused("This incident already has " + MAX_TICKETS + " Discord tickets.");
            JsonObject t = new JsonObject();
            t.addProperty("guild", guild);
            t.addProperty("channel", channel);
            t.addProperty("name", clip(name, 100));
            t.addProperty("linkedBy", clip(by, 60));
            t.addProperty("linkedAtMs", nowMs);
            JsonArray msgs = new JsonArray();
            if (earlier != null) for (JsonElement m : earlier) if (msgs.size() < MAX_TICKET_MESSAGES) msgs.add(m);
            t.add("messages", msgs);
            a.add(t);
            writeArray(folder(id).resolve("discord-tickets.json"), a);
            counts.remove(id);
            return true;
        }
    }

    /**
     * Adds one message to a linked ticket (bounded; the oldest are kept, so the start of the conversation survives).
     */
    public void addTicketMessage(String id, String channel, JsonObject message) {
        synchronized (lock) {
            if (!exists(id)) return;
            JsonArray a = readArray(folder(id).resolve("discord-tickets.json"));
            for (JsonElement e : a) {
                if (!(e instanceof JsonObject o) || !channel.equals(str(o, "channel"))) continue;
                JsonArray msgs = o.get("messages") instanceof JsonArray m ? m : new JsonArray();
                if (msgs.size() >= MAX_TICKET_MESSAGES) {
                    o.addProperty("truncated", true);
                } else {
                    String mid = str(message, "id");
                    for (JsonElement x : msgs)
                        if (x instanceof JsonObject xo && !mid.isEmpty() && mid.equals(str(xo, "id"))) return;   // seen
                    msgs.add(message);
                }
                o.add("messages", msgs);
                writeArray(folder(id).resolve("discord-tickets.json"), a);
                return;
            }
        }
    }

    // ------------------------------------------------------------------ bug report pictures (image-1.png / image-2.jpg ...)

    public static final int MAX_IMAGES = 3, MAX_IMAGE_BYTES = 3 * 1024 * 1024;
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    /**
     * "png", "jpg" or null (not an image this accepts), from the file's first bytes.
     */
    public static String imageType(byte[] b) {
        if (b == null || b.length < 8) return null;
        boolean png = true;
        for (int i = 0; i < PNG.length; i++)
            if (b[i] != PNG[i]) {
                png = false;
                break;
            }
        if (png) return "png";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "jpg";
        return null;
    }

    /**
     * Stores a picture a player attached to their report (PNG or JPEG, at most 3 MB, at most 3 per report).
     */
    public void addImage(String id, byte[] data) {
        String type = imageType(data);
        if (type == null) throw new Refused("A picture is not a PNG or JPEG image.");
        if (data.length > MAX_IMAGE_BYTES) throw new Refused("A picture is larger than 3 MB.");
        synchronized (lock) {
            require(id);
            List<String> have = images(id);
            if (have.size() >= MAX_IMAGES) throw new Refused("A report can have at most " + MAX_IMAGES + " pictures.");
            try {
                Path f = folder(id).resolve("image-" + (have.size() + 1) + "." + type), tmp = folder(id).resolve("image.tmp");
                Files.write(tmp, data);
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new Refused("Could not save a picture.");
            }
        }
    }

    /**
     * The report's picture file names, in order (image-1.png, image-2.jpg, ...).
     */
    public List<String> images(String id) {
        synchronized (lock) {
            List<String> out = new ArrayList<>();
            if (!exists(id)) return out;
            for (int n = 1; n <= MAX_IMAGES; n++)
                for (String ext : new String[]{"png", "jpg"})
                    if (Files.isRegularFile(folder(id).resolve("image-" + n + "." + ext)))
                        out.add("image-" + n + "." + ext);
            return out;
        }
    }

    /**
     * One picture's bytes, or null. name must be one of images(id).
     */
    public byte[] readImage(String id, String name) {
        synchronized (lock) {
            if (!exists(id) || name == null || !name.matches("image-[1-3]\\.(png|jpg)")) return null;
            try {
                Path f = folder(id).resolve(name);
                if (!Files.isRegularFile(f) || Files.size(f) > MAX_IMAGE_BYTES) return null;
                return Files.readAllBytes(f);
            } catch (IOException e) {
                return null;
            }
        }
    }

    /**
     * Remembers the bot's answer message in a ticket, so it can be updated when the incident changes.
     */
    public void setTicketAnswer(String id, String channel, String messageId) {
        synchronized (lock) {
            if (!exists(id)) return;
            JsonArray a = readArray(folder(id).resolve("discord-tickets.json"));
            for (JsonElement e : a)
                if (e instanceof JsonObject o && channel.equals(str(o, "channel"))) {
                    o.addProperty("answer", messageId);
                    writeArray(folder(id).resolve("discord-tickets.json"), a);
                    return;
                }
        }
    }

    /**
     * The ticket channel was deleted (ticket closed).
     */
    public void closeTicket(String id, String channel, long nowMs) {
        synchronized (lock) {
            if (!exists(id)) return;
            JsonArray a = readArray(folder(id).resolve("discord-tickets.json"));
            for (JsonElement e : a)
                if (e instanceof JsonObject o && channel.equals(str(o, "channel")) && !o.has("closedAtMs")) {
                    o.addProperty("closedAtMs", nowMs);
                    writeArray(folder(id).resolve("discord-tickets.json"), a);
                    return;
                }
        }
    }

    public boolean unlinkTicket(String id, String channel) {
        synchronized (lock) {
            require(id);
            JsonArray a = readArray(folder(id).resolve("discord-tickets.json")), keep = new JsonArray();
            boolean found = false;
            for (JsonElement e : a) {
                if (e instanceof JsonObject o && channel.equals(str(o, "channel"))) {
                    found = true;
                    continue;
                }
                keep.add(e);
            }
            if (found) {
                writeArray(folder(id).resolve("discord-tickets.json"), keep);
                counts.remove(id);
            }
            return found;
        }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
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
            if (list.size() >= MAX_NOTES)
                throw new Refused("This incident already has " + MAX_NOTES + " notes. Edit or delete one.");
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
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    private void saveNotes(String id, List<Note> list) {
        JsonArray a = new JsonArray();
        for (Note n : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", n.id());
            o.addProperty("author", n.author());
            o.addProperty("createdMs", n.createdMs());
            o.addProperty("editedMs", n.editedMs());
            o.addProperty("editedBy", n.editedBy());
            o.addProperty("text", n.text());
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

    /**
     * Stores the log text (already cut to MAX_LOG_CHARS by the caller) inside the incident folder.
     */
    public LogInfo addLog(String id, String name, String text, String by, String source, boolean truncated, long nowMs) {
        synchronized (lock) {
            require(id);
            if (text == null || text.isBlank()) throw new Refused("That log is empty.");
            if (text.length() > MAX_LOG_CHARS) throw new Refused("That log is too large.");
            List<LogInfo> list = readLogs(id);
            if (list.size() >= MAX_LOGS)
                throw new Refused("This incident already has " + MAX_LOGS + " logs. Remove one first.");
            long total = text.length();
            int maxN = 0;
            for (LogInfo l : list) {
                total += l.chars();
                maxN = Math.max(maxN, Integer.parseInt(l.file().substring(0, l.file().indexOf('_'))));
            }
            if (total > MAX_LOGS_TOTAL_CHARS)
                throw new Refused("The logs on this incident would be too large in total. Remove one first.");
            String label = Text.label(name, "log.txt");
            String file = (maxN + 1) + "_" + label;
            Path logsDir = folder(id).resolve("logs");
            try {
                Files.createDirectories(logsDir);
                writeAtomic(logsDir.resolve(file), text);
            } catch (IOException e) {
                throw new Refused("Could not save the log (disk problem; see the server log).");
            }
            LogInfo info = new LogInfo(file, label, clip(by, 32), nowMs, text.length(), truncated, clip(source, 200));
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
            try {
                Files.deleteIfExists(folder(id).resolve("logs").resolve(file));
            } catch (IOException e) {
                warn.accept("could not delete a log file: " + e.getMessage());
            }
            saveLogs(id, list);
            JsonArray keep = new JsonArray();
            for (JsonElement e : readAnalysis(id)) {
                try {
                    if (!e.getAsJsonObject().get("file").getAsString().equals(file)) keep.add(e);
                } catch (RuntimeException ignored) {
                }
            }
            writeArray(folder(id).resolve("analysis.json"), keep);
            ranks.remove(id);
            analysisCache.remove(id);
            return true;
        }
    }

    /**
     * The stored log text, or null. The file name must be one listed for this incident.
     */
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
                        o.get("chars").getAsInt(), o.has("truncated") && o.get("truncated").getAsBoolean(), clip(o.has("source") ? o.get("source").getAsString() : "", 200)));
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    private void saveLogs(String id, List<LogInfo> list) {
        JsonArray a = new JsonArray();
        for (LogInfo l : list) {
            JsonObject o = new JsonObject();
            o.addProperty("file", l.file());
            o.addProperty("name", l.name());
            o.addProperty("addedBy", l.addedBy());
            o.addProperty("atMs", l.atMs());
            o.addProperty("chars", l.chars());
            o.addProperty("truncated", l.truncated());
            o.addProperty("source", l.source());
            a.add(o);
        }
        writeArray(folder(id).resolve("logs.json"), a);
        counts.remove(id);
    }

    // ------------------------------------------------------------------ analysis and report

    /**
     * Parsed analysis.json per incident, checked against the file's time and size (so a hand edit is seen too). Guarded by lock.
     */
    private record CachedArray(long mtime, long size, JsonArray data) {
    }

    private final Map<String, CachedArray> analysisCache = new HashMap<>();
    private static final int MAX_CACHED = 2000;

    /**
     * Array of {file, name, atMs, report:{...}} written by the service. A copy: callers may change it freely.
     */
    public JsonArray readAnalysis(String id) {
        synchronized (lock) {
            require(id);
            return cachedAnalysis(id).deepCopy();
        }
    }

    /**
     * Caller holds lock. The cached array itself: never hand it out without deepCopy.
     */
    private JsonArray cachedAnalysis(String id) {
        Path p = folder(id).resolve("analysis.json");
        long mtime = -1, size = -1;
        try {
            if (Files.isRegularFile(p)) {
                mtime = Files.getLastModifiedTime(p).toMillis();
                size = Files.size(p);
            }
        } catch (IOException ignored) {
        }
        CachedArray c = analysisCache.get(id);
        if (c != null && c.mtime == mtime && c.size == size) return c.data;
        JsonArray data = mtime < 0 ? new JsonArray() : readArray(p);
        if (analysisCache.size() >= MAX_CACHED) analysisCache.clear();
        analysisCache.put(id, new CachedArray(mtime, size, data));
        return data;
    }

    /**
     * The parsed client session report, or null if none was sent.
     */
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
            try {
                writeAtomic(folder(id).resolve("session.json"), text);
            } catch (IOException e) {
                throw new Refused("Could not save (disk problem; see the server log).");
            }
        }
    }

    public void writeAnalysis(String id, JsonArray analysis) {
        synchronized (lock) {
            require(id);
            writeArray(folder(id).resolve("analysis.json"), analysis);
            analysisCache.remove(id);
            ranks.remove(id);
        }
    }

    /**
     * Best probable-cause rank over the attached logs' analysis (0 critical, 1 error, 2 warn, 9 none). Cached.
     */
    public int analysisRank(String id) {
        Integer c = ranks.get(id);
        if (c != null) return c;
        synchronized (lock) {
            if (!exists(id)) return 9;
            int best = 9;
            for (JsonElement e : cachedAnalysis(id)) {
                try {
                    for (JsonElement f : e.getAsJsonObject().getAsJsonObject("report").getAsJsonArray("root")) {
                        String sv = f.getAsJsonObject().get("severity").getAsString();
                        best = Math.min(best, sv.equals("critical") ? 0 : sv.equals("error") ? 1 : sv.equals("warn") ? 2 : 9);
                    }
                } catch (RuntimeException ignored) {
                }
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

    /**
     * Current status ("new" when never set).
     */
    public String status(String id) {
        List<StatusChange> h = statusHistory(id);
        return h.isEmpty() ? "new" : h.get(h.size() - 1).status();
    }

    /**
     * Status changes, oldest first (at most MAX_STATUS_HISTORY).
     */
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
                    if (STATUSES.contains(st) && out.size() < MAX_STATUS_HISTORY)
                        out.add(new StatusChange(st, clip(o.get("by").getAsString(), 32), o.get("atMs").getAsLong()));
                } catch (RuntimeException ignored) {
                }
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
                o.addProperty("status", c.status());
                o.addProperty("by", c.by());
                o.addProperty("atMs", c.atMs());
                a.add(o);
            }
            writeArray(folder(id).resolve("status.json"), a);
            statuses.remove(id);
        }
    }

    // ------------------------------------------------------------------ manual severity

    /**
     * Staff-chosen severity, or null when the automatic rating applies.
     */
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
                    if (SEVERITIES.contains(sv))
                        v = new SeverityOverride(sv, clip(o.get("by").getAsString(), 32), o.get("atMs").getAsLong());
                }
            } catch (IOException | RuntimeException ignored) {
            }
            severities.put(id, v);
            return v.severity().isEmpty() ? null : v;
        }
    }

    /**
     * severity = one of SEVERITIES, or "auto" / "" to go back to the automatic rating.
     */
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
                    o.addProperty("severity", severity);
                    o.addProperty("by", clip(by, 32));
                    o.addProperty("atMs", nowMs);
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
     *
     * @return number of folders deleted
     */
    public int prune(int maxFolders, long maxBytes, int maxAgeDays, long nowMs) {
        synchronized (lock) {
            List<String> ids = ids();
            Map<String, Long> size = new HashMap<>();
            Map<String, Boolean> protectedNotes = new HashMap<>();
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
                    if (!protectedNotes.get(id) && timeOf(id) < cutoff && archiveAndDelete(id)) {
                        left.remove(id);
                        total -= size.get(id);
                        deleted++;
                    }
                }
            }
            for (int pass = 0; pass < 2; pass++) {
                for (String id : new ArrayList<>(left)) {
                    if (left.size() <= maxFolders && total <= maxBytes) break;
                    if (left.size() <= 1) break;
                    if (pass == 0 && protectedNotes.get(id)) continue;
                    if (archiveAndDelete(id)) {
                        left.remove(id);
                        total -= size.get(id);
                        deleted++;
                    }
                }
            }
            return deleted;
        }
    }

    // ------------------------------------------------------------------ archive

    private volatile Path archiveDir;
    private volatile long archiveMaxBytes;

    /**
     * Old incidents removed by the limits are zipped into dir first (null = off). The archive is kept under maxBytes, oldest first.
     */
    public void setArchive(Path dir, long maxBytes) {
        this.archiveDir = dir;
        this.archiveMaxBytes = maxBytes;
    }

    /**
     * Caller holds lock. If archiving is on and fails, the incident is NOT deleted (it is tried again at the next prune).
     */
    private boolean archiveAndDelete(String id) {
        Path dir = archiveDir;
        if (dir != null) {
            try {
                Files.createDirectories(dir);
                Path src = folder(id), tmp = dir.resolve(id + ".zip.tmp"), dst = dir.resolve(id + ".zip");
                try (var z = new ZipOutputStream(Files.newOutputStream(tmp)); Stream<Path> s = Files.walk(src)) {
                    for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                        z.putNextEntry(new ZipEntry(id + "/" + src.relativize(p).toString().replace('\\', '/')));
                        Files.copy(p, z);
                        z.closeEntry();
                    }
                }
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                trimArchive(dir);
            } catch (IOException | RuntimeException e) {
                warn.accept("could not archive incident " + id + " (" + e.getClass().getSimpleName() + "); it is kept for now");
                return false;
            }
        }
        return delete(id);
    }

    private void trimArchive(Path dir) throws IOException {
        List<Path> zips = archived(dir);
        long total = 0;
        for (Path z : zips) total += Files.size(z);
        for (Path z : zips) {   // oldest first (ids start with the time)
            if (total <= archiveMaxBytes) break;
            long s = Files.size(z);
            Files.deleteIfExists(z);
            total -= s;
        }
    }

    private static List<Path> archived(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".zip") && validId(p.getFileName().toString().replaceFirst("\\.zip$", ""))).sorted().toList();
        }
    }

    /**
     * The archive for the panel: {id, bytes, atMs} newest first, and the total size.
     */
    public JsonObject archiveJson() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        long total = 0;
        Path dir = archiveDir;
        o.addProperty("enabled", dir != null);
        o.addProperty("maxBytes", archiveMaxBytes);
        if (dir != null) {
            try {
                List<Path> zips = new ArrayList<>(archived(dir));
                Collections.reverse(zips);
                for (Path z : zips) {
                    long s = Files.size(z);
                    total += s;
                    if (a.size() >= 500) continue;
                    JsonObject j = new JsonObject();
                    String id = z.getFileName().toString().replaceFirst("\\.zip$", "");
                    j.addProperty("id", id);
                    j.addProperty("code", IncidentCode.of(id));
                    j.addProperty("bytes", s);
                    j.addProperty("atMs", timeOf(id) == Long.MAX_VALUE ? 0 : timeOf(id));
                    a.add(j);
                }
            } catch (IOException ignored) {
            }
        }
        o.add("archived", a);
        o.addProperty("totalBytes", total);
        return o;
    }

    /**
     * The zip of one archived incident, or null.
     */
    public byte[] archiveZip(String id) {
        Path dir = archiveDir;
        if (dir == null || !validId(id)) return null;
        Path z = dir.resolve(id + ".zip");
        try {
            return Files.isRegularFile(z) && Files.size(z) < 200_000_000 ? Files.readAllBytes(z) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private long timeOf(String id) {
        try {
            return LocalDateTime.parse(id.substring(0, 16), STAMP).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (RuntimeException e) {
            try {
                return Files.getLastModifiedTime(folder(id)).toMillis();
            } catch (IOException | RuntimeException ex) {
                return Long.MAX_VALUE;
            }
        }
    }

    /**
     * Removes a whole incident folder (used when a client-only incident is merged into a server incident).
     */
    public boolean deleteIncident(String id) {
        synchronized (lock) {
            return validId(id) && Files.isDirectory(folder(id)) && delete(id);
        }
    }

    private boolean delete(String id) {
        Path f = folder(id);
        try (Stream<Path> s = Files.walk(f)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            counts.remove(id);
            statuses.remove(id);
            severities.remove(id);
            ranks.remove(id);
            analysisCache.remove(id);
            return true;
        } catch (IOException e) {
            warn.accept("could not delete old incident " + id + ": " + e.getMessage());
            return false;
        }
    }

    private static long folderSize(Path f) {
        try (Stream<Path> s = Files.walk(f)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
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
