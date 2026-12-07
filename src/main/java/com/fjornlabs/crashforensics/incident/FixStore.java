package com.fjornlabs.crashforensics.incident;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Fixes that worked, recorded by staff when they resolve an incident (crash-forensics/fixes.json). A fix is a short text
 * plus the targets it belongs to: "rule:&lt;rule id&gt;" (an analyzer finding) or "mod:&lt;mod id&gt;" (a mod named as cause or
 * a mod difference). Recording the same text again merges into the existing fix, so its count says how often it worked.
 * Also remembers which incidents a player was already told about, so the join message is sent once per incident.
 * Plain Java, thread-safe, bounded.
 */
public final class FixStore {
    public static final int MAX_FIXES = 500, MAX_TEXT = 300, MAX_INCIDENTS = 100, MAX_TARGETS = 20, MAX_NOTIFIED = 2_000;
    public static final Pattern TARGET = Pattern.compile("(rule:[A-Za-z0-9._-]{1,80}|mod:[a-z][a-z0-9_.-]{1,63}|word:[\\p{L}\\p{N}/][\\p{L}\\p{N} ._'+:/-]{1,58})");

    /**
     * "word:<phrase>" for a word or phrase staff typed (lower case, single spaces), or null when it is too short, too long
     * or has odd characters. A fix with a word target is suggested for every incident whose text contains it.
     */
    public static String wordTarget(String raw) {
        if (raw == null) return null;
        String w = raw.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
        String k = "word:" + w;
        return w.length() >= 2 && TARGET.matcher(k).matches() ? k : null;
    }

    /**
     * True when the text contains the word or phrase as whole words, ignoring case ("lag" is not in "flag").
     */
    public static boolean textHas(String text, String word) {
        if (text == null || word == null || word.isEmpty()) return false;
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(word) + "(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                .matcher(text.replaceAll("[ \\t]+", " ")).find();   // lines stay apart: a phrase never spans two actions
    }

    /**
     * Every word or phrase some fix is attached to (without the "word:" prefix).
     */
    public synchronized Set<String> words() {
        Set<String> out = new LinkedHashSet<>();
        for (Fix f : fixes) for (String t : f.targets) if (t.startsWith("word:")) out.add(t.substring(5));
        return out;
    }
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    public record Use(String incident, String by, long atMs) {
    }

    public record Fix(String id, String text, boolean tellPlayers, Set<String> targets, List<Use> uses) {
        public int count() {
            return uses.size();
        }

        public Use last() {
            return uses.get(uses.size() - 1);
        }
    }

    private final Path file;
    private final Consumer<String> warn;
    private final List<Fix> fixes = new ArrayList<>();
    private final Set<String> notified = new LinkedHashSet<>();

    public FixStore(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    private static String norm(String s) {
        return s.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /**
     * Records that this text fixed this incident. Merges with an existing fix of the same text. Throws Refused on bad input.
     */
    public synchronized Fix add(String text, boolean tellPlayers, Collection<String> targets, String incident, String by, long nowMs) {
        String t = Text.note(text == null ? "" : text, MAX_TEXT).replace('\n', ' ').replace("§", "");
        if (t.isBlank()) throw new Refused("Write what fixed it.");
        Set<String> tg = new LinkedHashSet<>();
        for (String x : targets) {
            if (TARGET.matcher(x).matches() && tg.size() < MAX_TARGETS) tg.add(x);
        }
        // no targets: the fix belongs to this incident only (shown there, never suggested for other incidents)
        Use use = new Use(incident, Text.note(by, 40), nowMs);
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!norm(f.text).equals(norm(t))) continue;
            Set<String> merged = new LinkedHashSet<>(f.targets);
            for (String x : tg) if (merged.size() < MAX_TARGETS) merged.add(x);
            List<Use> uses = new ArrayList<>(f.uses);
            uses.removeIf(u -> u.incident.equals(incident));
            uses.add(use);
            while (uses.size() > MAX_INCIDENTS) uses.remove(0);
            Fix n = new Fix(f.id, f.text, f.tellPlayers || tellPlayers, merged, uses);
            fixes.set(i, n);
            save();
            return n;
        }
        if (fixes.size() >= MAX_FIXES)
            throw new Refused("There are already " + MAX_FIXES + " fixes. Remove some first.");
        Fix n = new Fix(UUID.randomUUID().toString().substring(0, 8), t, tellPlayers, tg, new ArrayList<>(List.of(use)));
        fixes.add(n);
        save();
        return n;
    }

    /**
     * Staff confirm that an existing (suggested) fix also worked for this incident: one more use, nothing else changes.
     */
    public synchronized Fix confirm(String id, String incident, String by, long nowMs) {
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!f.id.equals(id)) continue;
            if (f.uses.stream().anyMatch(u -> u.incident.equals(incident)))
                throw new Refused("This fix is already counted for this incident.");
            List<Use> uses = new ArrayList<>(f.uses);
            uses.add(new Use(incident, Text.note(by, 40), nowMs));
            while (uses.size() > MAX_INCIDENTS) uses.remove(0);
            Fix n = new Fix(f.id, f.text, f.tellPlayers, f.targets, uses);
            fixes.set(i, n);
            save();
            return n;
        }
        throw new Refused("That fix no longer exists.");
    }

    /**
     * Staff edit a fix from the Fixes tab: new text, whether players are told, and which of its existing targets it keeps
     * (targets can only be removed here; at least one must stay). Its count and history are kept.
     */
    public synchronized Fix edit(String id, String text, boolean tellPlayers, Collection<String> keepTargets) {
        String t = Text.note(text == null ? "" : text, MAX_TEXT).replace('\n', ' ').replace("\u00a7", "");
        if (t.isBlank()) throw new Refused("The fix text cannot be empty.");
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!f.id.equals(id)) continue;
            for (Fix o : fixes)
                if (o != f && norm(o.text).equals(norm(t)))
                    throw new Refused("Another fix already has this text. Delete one of them instead.");
            Set<String> tg = new LinkedHashSet<>();
            for (String k : f.targets) if (keepTargets.contains(k)) tg.add(k);
            // words can also be added here (findings and mods only come from an incident)
            for (String k : keepTargets)
                if (k.startsWith("word:") && TARGET.matcher(k).matches() && tg.size() < MAX_TARGETS) tg.add(k);
            if (tg.isEmpty() && !f.targets.isEmpty())
                throw new Refused("Keep at least one finding or mod for this fix.");
            Fix n = new Fix(f.id, t, tellPlayers, tg, f.uses);
            fixes.set(i, n);
            save();
            return n;
        }
        throw new Refused("That fix no longer exists.");
    }

    /**
     * A fix from another server (Share): added with one use marked "imported" (no incident), or its targets merged into a fix
     * with the same text. apply = false only says what would happen. Returns "new", "merged" or "same".
     */
    public synchronized String importFix(String text, boolean tellPlayers, Collection<String> targets, long nowMs, boolean apply) {
        String t = Text.note(text == null ? "" : text, MAX_TEXT).replace('\n', ' ').replace("\u00a7", "");
        if (t.isBlank()) throw new Refused("A fix without text.");
        Set<String> tg = new LinkedHashSet<>();
        for (String x : targets) {
            if (TARGET.matcher(x).matches() && tg.size() < MAX_TARGETS) tg.add(x);
        }
        if (tg.isEmpty()) throw new Refused("A fix without a finding or mod.");
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!norm(f.text).equals(norm(t))) continue;
            if (f.targets.containsAll(tg)) return "same";
            if (apply) {
                Set<String> merged = new LinkedHashSet<>(f.targets);
                for (String x : tg) if (merged.size() < MAX_TARGETS) merged.add(x);
                fixes.set(i, new Fix(f.id, f.text, f.tellPlayers, merged, f.uses));
                save();
            }
            return "merged";
        }
        if (fixes.size() >= MAX_FIXES) throw new Refused("There are already " + MAX_FIXES + " fixes.");
        if (apply) {
            fixes.add(new Fix(UUID.randomUUID().toString().substring(0, 8), t, tellPlayers, tg, new ArrayList<>(List.of(new Use("", "imported", nowMs)))));
            save();
        }
        return "new";
    }

    public synchronized void remove(String id) {
        if (!fixes.removeIf(f -> f.id.equals(id))) throw new Refused("That fix no longer exists.");
        save();
    }

    /**
     * Every fix, most used first.
     */
    public synchronized List<Fix> all() {
        return fixes.stream().sorted(Comparator.comparingInt(Fix::count).reversed().thenComparing(f -> -f.last().atMs)).toList();
    }

    /** Fixes that share at least one target, most used first. */
    /**
     * Fixes recorded or confirmed on this incident (including ones that belong to it only).
     */
    public synchronized List<Fix> forIncident(String incident) {
        return fixes.stream().filter(f -> f.uses.stream().anyMatch(u -> u.incident.equals(incident))).toList();
    }

    public synchronized List<Fix> forTargets(Collection<String> targets) {
        Set<String> want = new LinkedHashSet<>(targets);
        return fixes.stream().filter(f -> f.targets.stream().anyMatch(want::contains))
                .sorted(Comparator.comparingInt(Fix::count).reversed().thenComparing(f -> -f.last().atMs)).toList();
    }

    /**
     * The texts of the fixes recorded or confirmed on this incident.
     */
    public synchronized List<String> usedOn(String incident) {
        List<String> out = new ArrayList<>();
        for (Fix f : fixes) if (f.uses.stream().anyMatch(u -> u.incident.equals(incident))) out.add(f.text);
        return out;
    }

    /**
     * How many times fixes were recorded or confirmed since this time (for the digest).
     */
    public synchronized int usesSince(long fromMs) {
        int n = 0;
        for (Fix f : fixes)
            for (Use u : f.uses)
                if (u.atMs >= fromMs && !u.incident.isEmpty()) n++;   // imported ones were not used here
        return n;
    }

    /**
     * True the first time this incident is passed in; afterwards false.
     */
    public synchronized boolean markNotified(String incident) {
        if (notified.contains(incident)) return false;
        notified.add(incident);
        while (notified.size() > MAX_NOTIFIED) notified.remove(notified.iterator().next());
        save();
        return true;
    }

    public synchronized boolean wasNotified(String incident) {
        return notified.contains(incident);
    }

    public static JsonObject json(Fix f) {
        JsonObject o = new JsonObject();
        o.addProperty("id", f.id);
        o.addProperty("text", f.text);
        o.addProperty("tellPlayers", f.tellPlayers);
        JsonArray tg = new JsonArray();
        f.targets.forEach(tg::add);
        o.add("targets", tg);
        JsonArray us = new JsonArray();
        for (Use u : f.uses) {
            JsonObject x = new JsonObject();
            x.addProperty("incident", u.incident);
            x.addProperty("by", u.by);
            x.addProperty("atMs", u.atMs);
            us.add(x);
        }
        o.add("uses", us);
        return o;
    }

    // ---------------------------------------------------------------- persistence

    private void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 2_000_000) return;
            if (!(JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)) instanceof JsonObject root))
                return;
            if (root.get("fixes") instanceof JsonArray a) {
                for (JsonElement e : a) {
                    if (!(e instanceof JsonObject o) || fixes.size() >= MAX_FIXES) continue;
                    try {
                        Set<String> tg = new LinkedHashSet<>();
                        for (JsonElement t : o.getAsJsonArray("targets"))
                            if (TARGET.matcher(t.getAsString()).matches()) tg.add(t.getAsString());
                        List<Use> uses = new ArrayList<>();
                        for (JsonElement u : o.getAsJsonArray("uses")) {
                            JsonObject x = u.getAsJsonObject();
                            uses.add(new Use(x.get("incident").getAsString(), Text.note(x.get("by").getAsString(), 40), x.get("atMs").getAsLong()));
                        }
                        if (uses.isEmpty()) continue;
                        fixes.add(new Fix(o.get("id").getAsString(), Text.note(o.get("text").getAsString(), MAX_TEXT), o.get("tellPlayers").getAsBoolean(), tg, uses));
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            if (root.get("notified") instanceof JsonArray n) for (JsonElement e : n)
                if (notified.size() < MAX_NOTIFIED && e.isJsonPrimitive()) notified.add(e.getAsString());
        } catch (IOException | RuntimeException ex) {
            warn.accept("fixes.json could not be read, starting empty: " + ex.getMessage());
        }
    }

    private void save() {
        JsonObject root = new JsonObject();
        JsonArray a = new JsonArray();
        for (Fix f : fixes) a.add(json(f));
        root.add("fixes", a);
        JsonArray n = new JsonArray();
        notified.forEach(n::add);
        root.add("notified", n);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new Refused("Could not save fixes.json (disk problem; see the server log).");
        }
    }
}
