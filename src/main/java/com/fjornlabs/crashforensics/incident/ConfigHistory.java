package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.Redactor;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The server's config files over time (crash-forensics/config-history.json): config/, defaultconfigs/ and
 * server.properties are compared with the last look at every start and every 30 minutes; added, removed and changed files
 * are recorded with the lines that changed. Like the mod timeline, each change gets the incident rate before and after it.
 * <p>
 * Config files can hold secrets: a line whose key looks like a password, token or key has its value replaced by
 * "(hidden)", and IP addresses and home-folder names are removed, before anything is stored. Only text files up to
 * 256 KB are compared line by line; bigger ones by checksum only. The last contents are kept compressed in
 * config-last.json.gz (at most 8 MB). Bounded (300 changes, 3000 files, 20 lines per file).
 * Writer thread only (file IO).
 */
public final class ConfigHistory {
    private static final int MAX_ENTRIES = 300, MAX_FILES = 3000, MAX_LINES_PER_FILE = 20, MAX_LINE = 200;
    private static final long MAX_TEXT_BYTES = 256 * 1024, MAX_KEPT_BYTES = 8_000_000, WINDOW_MS = 7L * 86_400_000L;
    private static final Set<String> TEXT = Set.of("toml", "json", "json5", "properties", "cfg", "conf", "txt", "yml", "yaml", "ini", "snbt", "js", "zs", "csv");
    private static final Pattern SECRET = Pattern.compile("(?i)(pass(word|wd)?|secret|token|api[-_.]?key|private[-_.]?key|webhook|credential|auth)");
    private static final Pattern KEY_VALUE = Pattern.compile("^(\\s*\"?[^=:\"]{1,120}\"?\\s*[=:]\\s*)(.+)$");

    private final Path gameDir, file, lastFile;
    private final Consumer<String> warn;
    private final List<JsonObject> entries = new ArrayList<>();
    /**
     * relative path -> checksum, and the text of the files small enough to compare by line.
     */
    private Map<String, String> sums = new TreeMap<>();
    private Map<String, String> texts = new TreeMap<>();
    private boolean haveBaseline;

    public ConfigHistory(Path gameDir, Path root, Consumer<String> warn) {
        this.gameDir = gameDir;
        this.file = root.resolve("config-history.json");
        this.lastFile = root.resolve("config-last.json.gz");
        this.warn = warn;
        load();
    }

    /**
     * Looks at the config files now. Returns how many files changed (0 the very first time: that is the baseline).
     */
    public synchronized int check(long nowMs) {
        Map<String, String> nowSums = new TreeMap<>(), nowTexts = new TreeMap<>();
        scan(nowSums, nowTexts);
        if (!haveBaseline) {
            sums = nowSums;
            texts = nowTexts;
            haveBaseline = true;
            saveLast();
            return 0;
        }
        JsonArray changes = new JsonArray();
        Set<String> all = new LinkedHashSet<>(sums.keySet());
        all.addAll(nowSums.keySet());
        for (String f : all) {
            String a = sums.get(f), b = nowSums.get(f);
            if (a != null && a.equals(b)) continue;
            JsonObject c = new JsonObject();
            c.addProperty("file", f);
            c.addProperty("kind", a == null ? "added" : b == null ? "removed" : "changed");
            if (a != null && b != null) diff(c, f, texts.get(f), nowTexts.get(f));
            changes.add(c);
            if (changes.size() >= 100) break;
        }
        sums = nowSums;
        texts = nowTexts;
        saveLast();
        if (changes.isEmpty()) return 0;
        JsonObject entry = new JsonObject();
        entry.addProperty("atMs", nowMs);
        entry.add("changes", changes);
        entries.add(entry);
        while (entries.size() > MAX_ENTRIES) entries.remove(0);
        save();
        return changes.size();
    }

    private void scan(Map<String, String> outSums, Map<String, String> outTexts) {
        List<Path> files = new ArrayList<>();
        for (String dir : new String[]{"config", "defaultconfigs"}) {
            Path d = gameDir.resolve(dir);
            if (!Files.isDirectory(d)) continue;
            try (Stream<Path> st = Files.walk(d, 6)) {
                st.filter(Files::isRegularFile).filter(ConfigHistory::isConfigFile).limit(MAX_FILES - files.size()).forEach(files::add);
            } catch (IOException | RuntimeException ignored) {
            }
        }
        Path props = gameDir.resolve("server.properties");
        if (Files.isRegularFile(props)) files.add(props);
        long kept = 0;
        for (Path p : files) {
            String rel = gameDir.relativize(p).toString().replace('\\', '/');
            try {
                long size = Files.size(p);
                if (size > 20_000_000) {
                    outSums.put(rel, "size:" + size);
                    continue;
                }
                byte[] data = Files.readAllBytes(p);
                String sum = sha(rel.equals("server.properties") ? withoutTimestamp(data) : data);
                outSums.put(rel, sum);
                if (size <= MAX_TEXT_BYTES && TEXT.contains(ext(rel)) && kept + size <= MAX_KEPT_BYTES) {
                    outTexts.put(rel, new String(data, StandardCharsets.UTF_8));
                    kept += size;
                }
            } catch (IOException | RuntimeException ignored) {
            }
        }
    }

    /**
     * Only real config files: text config formats, not temporary, cache or data files mods keep in config/.
     */
    private static boolean isConfigFile(Path p) {
        String rel = p.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!TEXT.contains(ext(name)) || name.startsWith(".") || name.endsWith(".tmp") || name.endsWith(".bak") || name.endsWith(".old"))
            return false;
        for (String seg : rel.split("/"))
            if (seg.startsWith("tmp") || seg.equals("cache") || seg.equals("caches") || seg.equals("backups") || seg.equals("logs"))
                return false;
        return true;
    }

    /**
     * server.properties starts with a "#date" comment Minecraft rewrites at every start: not a change.
     */
    private static byte[] withoutTimestamp(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        StringBuilder b = new StringBuilder();
        for (String ln : s.split("\r?\n")) if (!ln.startsWith("#")) b.append(ln).append('\n');
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Lines only in the old file (removed) and only in the new one (added), ignoring order and blank lines.
     */
    private static void diff(JsonObject c, String rel, String before, String after) {
        if (before == null || after == null) {
            c.addProperty("note", "Not a small text file: only known to have changed.");
            return;
        }
        boolean props = rel.equals("server.properties");
        List<String> a = lines(before, props), b = lines(after, props);
        Set<String> inA = new LinkedHashSet<>(a), inB = new LinkedHashSet<>(b);
        JsonArray removed = new JsonArray(), added = new JsonArray();
        int more = 0;
        for (String x : inA)
            if (!inB.contains(x)) {
                if (removed.size() + added.size() < MAX_LINES_PER_FILE) removed.add(safe(x));
                else more++;
            }
        for (String x : inB)
            if (!inA.contains(x)) {
                if (removed.size() + added.size() < MAX_LINES_PER_FILE) added.add(safe(x));
                else more++;
            }
        if (!removed.isEmpty()) c.add("removed", removed);
        if (!added.isEmpty()) c.add("added", added);
        if (more > 0) c.addProperty("more", more);
        if (removed.isEmpty() && added.isEmpty()) c.addProperty("note", "Only the order, spacing or comments changed.");
    }

    private static List<String> lines(String s, boolean dropComments) {
        List<String> out = new ArrayList<>();
        for (String ln : s.split("\r?\n")) {
            String t = ln.strip();
            if (t.isEmpty() || (dropComments && t.startsWith("#"))) continue;
            out.add(t);
        }
        return out;
    }

    /**
     * Hides the value of anything that looks like a secret; removes IPs and home-folder names; shortens.
     */
    static String safe(String line) {
        String l = line;
        var m = KEY_VALUE.matcher(l);
        if (m.matches() && SECRET.matcher(m.group(1)).find() && !m.group(2).isBlank() && !m.group(2).strip().matches("\"?\"?"))
            l = m.group(1) + "(hidden)";
        else if (SECRET.matcher(l).find() && l.length() > 24 && !l.contains("=") && !l.contains(":"))
            l = "(a line that may hold a secret, hidden)";
        return Redactor.clean(ClientUploads.redact(l), MAX_LINE);
    }

    private static String ext(String rel) {
        int i = rel.lastIndexOf('.');
        return i < 0 ? "" : rel.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).substring(0, 20);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(Arrays.hashCode(data));
        }
    }

    /**
     * Removes one recorded change (by its time) for good. Returns false if there is none at that time.
     */
    public synchronized boolean delete(long atMs) {
        boolean removed = entries.removeIf(e -> e.has("atMs") && e.get("atMs").getAsLong() == atMs);
        if (removed) save();
        return removed;
    }

    /**
     * Forgets changes older than the cut-off (the incidents they could be compared with are gone by then). Returns how many.
     */
    public synchronized int prune(long olderThanMs) {
        int before = entries.size();
        entries.removeIf(e -> !e.has("atMs") || e.get("atMs").getAsLong() < olderThanMs);
        if (entries.size() != before) save();
        return before - entries.size();
    }

    /**
     * Newest first, each with incidents per day before and after it.
     */
    public synchronized JsonArray json(List<IncidentView> views, long nowMs) {
        JsonArray out = new JsonArray();
        for (int i = entries.size() - 1; i >= 0; i--) {
            JsonObject e = entries.get(i).deepCopy();
            long t = e.get("atMs").getAsLong();
            long prev = i > 0 ? entries.get(i - 1).get("atMs").getAsLong() : Long.MIN_VALUE;
            long next = i + 1 < entries.size() ? entries.get(i + 1).get("atMs").getAsLong() : Long.MAX_VALUE;
            ModHistory.rate(e, "before", views, Math.max(t - WINDOW_MS, prev), t);
            ModHistory.rate(e, "after", views, t, Math.min(Math.min(t + WINDOW_MS, next), nowMs));
            out.add(e);
        }
        return out;
    }

    private synchronized void load() {
        try {
            if (Files.isRegularFile(file) && Files.size(file) <= 4_000_000) {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.get("changes") instanceof JsonArray a) for (JsonElement e : a)
                    if (e instanceof JsonObject x && entries.size() < MAX_ENTRIES) entries.add(x);
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("config-history.json could not be read; starting a new history");
            entries.clear();
        }
        try {
            if (Files.isRegularFile(lastFile) && Files.size(lastFile) <= 4_000_000) {
                try (InputStream in = new GZIPInputStream(Files.newInputStream(lastFile))) {
                    byte[] data = in.readNBytes((int) (MAX_KEPT_BYTES * 2 + 2_000_000));
                    JsonObject o = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
                    for (var e : o.getAsJsonObject("sums").entrySet()) sums.put(e.getKey(), e.getValue().getAsString());
                    for (var e : o.getAsJsonObject("texts").entrySet())
                        texts.put(e.getKey(), e.getValue().getAsString());
                    haveBaseline = true;
                }
            }
        } catch (IOException | RuntimeException e) {
            sums.clear();
            texts.clear();
            haveBaseline = false;   // the next check becomes the new baseline
        }
    }

    private void save() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        entries.forEach(a::add);
        o.add("changes", a);
        try {
            SuspectsRunner.writeAtomic(file, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(o) + "\n");
        } catch (IOException e) {
            warn.accept("could not save config-history.json: " + e.getMessage());
        }
    }

    /**
     * The last contents, compressed. Unredacted: it stays on the server, next to the files it copies, and is never served.
     */
    private void saveLast() {
        JsonObject o = new JsonObject();
        JsonObject s = new JsonObject(), t = new JsonObject();
        sums.forEach(s::addProperty);
        texts.forEach(t::addProperty);
        o.add("sums", s);
        o.add("texts", t);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (OutputStream gz = new GZIPOutputStream(bos)) {
                gz.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            Path tmp = lastFile.resolveSibling(lastFile.getFileName() + ".tmp");
            Files.write(tmp, bos.toByteArray());
            Files.move(tmp, lastFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            warn.accept("could not save config-last.json.gz: " + e.getMessage());
        }
    }
}
