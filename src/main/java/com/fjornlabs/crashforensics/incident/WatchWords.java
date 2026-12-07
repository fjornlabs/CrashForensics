package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Staff-chosen words (crash-forensics/watch-words.json). Every newly attached log is checked; the first line that contains
 * a word (plain text, ignoring case, never a regular expression) is recorded as a hit, once per word and incident.
 * Bounded: 50 words, the last 200 hits. Thread-safe.
 */
public final class WatchWords {
    public static final int MAX_WORDS = 50, MAX_HITS = 200;

    public record Word(String word, String by, long atMs) {
    }

    public record Hit(String word, String incident, String log, int line, String text, long atMs, boolean dismissed) {
        public Hit(String word, String incident, String log, int line, String text, long atMs) {
            this(word, incident, log, line, text, atMs, false);
        }

        public JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("word", word);
            o.addProperty("incident", incident);
            o.addProperty("log", log);
            o.addProperty("line", line);
            o.addProperty("text", text);
            o.addProperty("atMs", atMs);
            if (dismissed) o.addProperty("dismissed", true);
            return o;
        }
    }

    private final Path file;
    private final Consumer<String> warn;
    private final List<Word> words = new ArrayList<>();
    private final List<Hit> hits = new ArrayList<>();

    public WatchWords(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    public synchronized void add(String word, String by, long nowMs) {
        String w = Text.note(word == null ? "" : word, 60).replace('\n', ' ').strip();
        if (w.length() < 3) throw new Refused("A watch word needs at least 3 characters.");
        for (Word x : words) if (x.word.equalsIgnoreCase(w)) throw new Refused("That word is already watched.");
        if (words.size() >= MAX_WORDS)
            throw new Refused("There are already " + MAX_WORDS + " watch words. Remove one first.");
        words.add(new Word(w, Text.note(by, 40), nowMs));
        save();
    }

    public synchronized void remove(String word) {
        if (!words.removeIf(x -> x.word.equalsIgnoreCase(word == null ? "" : word.strip())))
            throw new Refused("That word is not watched.");
        save();
    }

    /**
     * Hides a hit (dismiss), shows it again (restore), or removes it (delete). One hit = one word in one incident.
     */
    public synchronized void changeHit(String word, String incident, String action) {
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            if (!h.word.equalsIgnoreCase(word == null ? "" : word) || !h.incident.equals(incident)) continue;
            switch (action) {
                case "dismiss" -> hits.set(i, new Hit(h.word, h.incident, h.log, h.line, h.text, h.atMs, true));
                case "restore" -> hits.set(i, new Hit(h.word, h.incident, h.log, h.line, h.text, h.atMs, false));
                case "delete" -> hits.remove(i);
                default -> throw new Refused("unknown action");
            }
            save();
            return;
        }
        throw new Refused("That match is not in the list any more.");
    }

    /**
     * Checks one newly attached log. Returns the new hits (also stored).
     */
    public List<Hit> check(String incident, String logName, String text, long nowMs) {
        List<Word> ws;
        synchronized (this) {
            if (words.isEmpty()) return List.of();
            ws = List.copyOf(words);
        }
        String lower = text.toLowerCase(Locale.ROOT);
        List<Hit> found = new ArrayList<>();
        for (Word w : ws) {
            String needle = w.word.toLowerCase(Locale.ROOT);
            int at = lower.indexOf(needle);
            if (at < 0) continue;
            int lineNo = 1;
            for (int i = 0; i < at; i++) if (text.charAt(i) == '\n') lineNo++;
            int s = text.lastIndexOf('\n', at) + 1, e = text.indexOf('\n', at);
            String line = text.substring(s, e < 0 ? text.length() : e).strip();
            found.add(new Hit(w.word, incident, Text.note(logName, 80), lineNo, Text.note(line, 300), nowMs));
        }
        if (found.isEmpty()) return found;
        List<Hit> fresh = new ArrayList<>();
        synchronized (this) {
            for (Hit h : found) {
                boolean seen = hits.stream().anyMatch(x -> x.word.equalsIgnoreCase(h.word) && x.incident.equals(h.incident));
                if (seen) continue;
                hits.add(h);
                fresh.add(h);
            }
            while (hits.size() > MAX_HITS) hits.remove(0);
            if (!fresh.isEmpty()) save();
        }
        return fresh;
    }

    public synchronized JsonObject json() {
        JsonObject o = new JsonObject();
        JsonArray w = new JsonArray();
        for (Word x : words) {
            JsonObject j = new JsonObject();
            j.addProperty("word", x.word);
            j.addProperty("by", x.by);
            j.addProperty("atMs", x.atMs);
            w.add(j);
        }
        o.add("words", w);
        JsonArray h = new JsonArray();
        for (int i = hits.size() - 1; i >= 0; i--) h.add(hits.get(i).json());
        o.add("hits", h);
        return o;
    }

    private synchronized void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 2_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            if (o.get("words") instanceof JsonArray a) for (JsonElement e : a) {
                JsonObject j = e.getAsJsonObject();
                String w = Text.note(j.get("word").getAsString(), 60).strip();
                if (w.length() >= 3 && words.size() < MAX_WORDS)
                    words.add(new Word(w, j.has("by") ? Text.note(j.get("by").getAsString(), 40) : "", j.has("atMs") ? j.get("atMs").getAsLong() : 0));
            }
            if (o.get("hits") instanceof JsonArray a) for (JsonElement e : a) {
                JsonObject j = e.getAsJsonObject();
                if (hits.size() < MAX_HITS && IncidentStore.validId(j.get("incident").getAsString()))
                    hits.add(new Hit(j.get("word").getAsString(), j.get("incident").getAsString(), j.get("log").getAsString(), j.get("line").getAsInt(), Text.note(j.get("text").getAsString(), 300), j.get("atMs").getAsLong(),
                            j.has("dismissed") && j.get("dismissed").getAsBoolean()));
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("watch-words.json could not be read, starting empty");
            words.clear();
            hits.clear();
        }
    }

    private void save() {
        JsonObject o = new JsonObject();
        JsonArray w = new JsonArray();
        for (Word x : words) {
            JsonObject j = new JsonObject();
            j.addProperty("word", x.word);
            j.addProperty("by", x.by);
            j.addProperty("atMs", x.atMs);
            w.add(j);
        }
        o.add("words", w);
        JsonArray h = new JsonArray();
        for (Hit x : hits) h.add(x.json());
        o.add("hits", h);
        try {
            SuspectsRunner.writeAtomic(file, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(o) + "\n");
        } catch (IOException e) {
            warn.accept("could not save watch-words.json: " + e.getMessage());
        }
    }
}
